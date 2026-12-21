package io.specferry.apps.server.auth.external;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.specferry.apps.server.auth.AuthAuditRecorder;
import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.apps.server.auth.LoginRateLimiter;
import io.specferry.apps.server.auth.SessionService;
import io.specferry.apps.server.service.AccountProvisioningService;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.AuthenticationFailed;
import io.specferry.core.policy.Effect;
import io.specferry.core.policy.ExternalIdentity;
import io.specferry.core.policy.ExternalLoginCommand;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 第三方登录主流程（docs/25 §4.4）：调连接器 → 找到或创建账号 → 建会话。限速与审计和本地登录
 * 同一套（{@link LoginRateLimiter}，username 维度用 {@code provider code + ':' + 输入的账号}）。
 *
 * <p>失败对外统一 401「登录失败」（{@code GlobalExceptionHandler} 把 {@code AuthenticationFailed}
 * 映射好），原因码只进审计：对方拒绝 {@code AUTH_EXTERNAL_REJECTED}、对方不可用/超时/格式错
 * {@code EXTERNAL_UNAVAILABLE}、账号停用 {@code AUTH_ACCOUNT_DISABLED}、没有账号且未开自动创建
 * {@code AUTH_NO_ACCOUNT}。找不到或已停用的登录方式同样按失败处理（{@code AUTH_PROVIDER_UNKNOWN}）。
 *
 * <p>第三方身份按「登录方式 + 对方的账号标识」认人（identity.issuer = {@code provider:<code>}），
 * 不因用户名或邮箱相同就合并本地账号。自动创建的账号：状态正常、没有本地密码、平台角色固定为无、
 * 不建个人空间，审计 {@code user.auto_provision}。
 */
public class ExternalLoginService {

    private static final Logger log = LoggerFactory.getLogger(ExternalLoginService.class);

    /** 登录成功与各类失败原因写入审计的 reason_code（对齐 AuthServiceImpl）。 */
    static final String REASON_LOGIN_OK = "AUTH_OK";

    /** 审计原因码（与连接器同一套，docs/25 §4.6）。 */
    static final String REASON_REJECTED = CustomHttpConnector.REASON_REJECTED;
    static final String REASON_UNAVAILABLE = CustomHttpConnector.REASON_UNAVAILABLE;

    /** 找不到或已停用的登录方式（按失败处理，docs/25 §4.4 第 2 步）。 */
    static final String REASON_PROVIDER_UNKNOWN = "AUTH_PROVIDER_UNKNOWN";

    /** 自动建号审计。 */
    static final String ACTION_AUTO_PROVISION = "user.auto_provision";
    static final String REASON_AUTO_PROVISIONED = "USER_AUTO_PROVISIONED";

    private static final String SELECT_ACCOUNT_BY_EXTERNAL_IDENTITY =
            "SELECT u.id, u.display_name, u.state, u.contact_email FROM " + AuthSchema.TABLE_IDENTITY + " i"
                    + " JOIN " + AuthSchema.TABLE_USER_ACCOUNT + " u ON u.id = i.user_id"
                    + " WHERE i.issuer = ? AND i.subject = ?";

    private final LoginProviderService providers;

    private final LoginRateLimiter rateLimiter;

    private final AuthAuditRecorder auditRecorder;

    private final AccountProvisioningService provisioning;

    private final SessionService sessions;

    private final JdbcTemplate jdbcTemplate;

    private final ObjectMapper objectMapper;

    public ExternalLoginService(LoginProviderService providers, LoginRateLimiter rateLimiter,
            AuthAuditRecorder auditRecorder, AccountProvisioningService provisioning, SessionService sessions,
            JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.providers = Objects.requireNonNull(providers, "providers must not be null");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.provisioning = Objects.requireNonNull(provisioning, "provisioning must not be null");
        this.sessions = Objects.requireNonNull(sessions, "sessions must not be null");
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    // ------------------------------------------------------------------
    // 自定义登录接口（POST /auth/providers/{code}/login）
    // ------------------------------------------------------------------

    /**
     * 用自定义登录接口登录：限速 → 找登录方式 → 连接器校验 → 找到或创建账号 → 建会话。
     *
     * @return 登录结果（供控制器返回 MeResponse；会话已建立）
     */
    public LoginResult loginByPassword(String code, String username, String password, String clientIp,
            HttpServletRequest request, HttpServletResponse response) {
        LoginProviderService.ProviderRecord provider = requireEnabledProvider(code);
        String rateKey = rateKey(code, username);
        rateLimiter.checkNotLocked(rateKey, clientIp);
        if (!(providers.typedConfig(provider) instanceof CustomHttpConfig config)) {
            // OIDC 类型不走账号密码入口
            throw new AuthenticationFailed(REASON_PROVIDER_UNKNOWN);
        }
        char[] credential = password == null ? new char[0] : password.toCharArray();
        ExternalLoginCommand command = new ExternalLoginCommand(code, username, credential, null);
        try {
            // 连接器在 verify 的 finally 里抹除凭据（ExternalLoginCommand 契约）；源数组这里再抹一次
            ExternalIdentity identity = new CustomHttpConnector(config, objectMapper).verify(command);
            rateLimiter.recordSuccess(rateKey, clientIp);
            return completeLogin(provider, identity, clientIp, request, response);
        } catch (AuthenticationFailed e) {
            onLoginFailure(rateKey, clientIp, code, username, e);
            throw e;
        } finally {
            java.util.Arrays.fill(credential, '\0');
        }
    }

    // ------------------------------------------------------------------
    // OpenID Connect（GET /auth/providers/{code}/start 与 /callback）
    // ------------------------------------------------------------------

    /** start 结果：授权页地址与一次性 state Cookie（HttpOnly、SameSite=Lax、10 分钟）。 */
    public record OidcStart(String authorizeUrl, org.springframework.http.ResponseCookie stateCookie) {
    }

    /** 组装 OIDC 授权跳转；登录方式不存在、已停用或不是 OIDC 时返回空（控制器 404）。 */
    public Optional<OidcStart> startOidc(String code, HttpServletRequest request) {
        Optional<LoginProviderService.ProviderRecord> provider = providers.findEnabledByCode(code);
        if (provider.isEmpty() || !OidcConfig.KIND.equals(provider.get().kind())) {
            return Optional.empty();
        }
        return newOidcConnector(provider.get()).map(connector -> {
            JsonNode discovery = connector.discover();
            OidcConnector.AuthorizationRequest authorization = connector.start(discovery,
                    redirectUri(request, code), code);
            return new OidcStart(authorization.authorizeUrl(), authorization.stateCookie());
        });
    }

    /**
     * OIDC 回调：换令牌 → 登录 →（控制器）302 回工作台。
     *
     * @param stateCookie state Cookie 原值；null/不匹配一律拒绝
     * @return 登录结果（会话已建立）
     */
    public LoginResult completeOidc(String code, String authorizationCode, String stateParam,
            String stateCookieValue, String clientIp, HttpServletRequest request, HttpServletResponse response) {
        LoginProviderService.ProviderRecord provider = requireEnabledProvider(code);
        if (!OidcConfig.KIND.equals(provider.kind())) {
            throw new AuthenticationFailed(REASON_PROVIDER_UNKNOWN);
        }
        OidcConnector connector = newOidcConnector(provider)
                .orElseThrow(() -> new AuthenticationFailed(REASON_PROVIDER_UNKNOWN));
        JsonNode discovery = connector.discover();
        try {
            ExternalIdentity identity = connector.callback(code, discovery, authorizationCode, stateParam,
                    stateCookieValue, redirectUri(request, code));
            return completeLogin(provider, identity, clientIp, request, response);
        } catch (AuthenticationFailed e) {
            // OIDC 没有可限速的输入账号维度：失败只记 IP 维度（对方重试与撞库都在 IP 维度锁定）
            onLoginFailure(rateKey(code, ""), clientIp, code, null, e);
            throw e;
        }
    }

    // ------------------------------------------------------------------
    // 找到或创建账号（docs/25 §4.4）
    // ------------------------------------------------------------------

    /**
     * 找到或创建账号 → 建会话 → 审计。已停用账号拒绝；未开自动创建且无身份拒绝；开启时自动建号
     * （不建个人空间，按默认设置加入空间并授予两字段角色）。
     *
     * <p>事务边界：多语句的建号单元在 {@link AccountProvisioningService#provisionExternalAccount}
     * （独立 bean 的 @Transactional，经代理生效）；资料同步是单条 UPDATE；审计经 {@code AuditSink}
     * 独立事务追加。这里不加 @Transactional，避免登录路径的 HTTP 调用被事务拖住。
     */
    public LoginResult completeLogin(LoginProviderService.ProviderRecord provider, ExternalIdentity identity,
            String clientIp, HttpServletRequest request, HttpServletResponse response) {
        Optional<AccountRow> existing = findAccount(provider.issuer(), identity.subject());
        boolean provisioned = false;
        ObjectId userId;
        String displayName;
        String email = identity.email();
        if (existing.isPresent()) {
            AccountRow row = existing.get();
            if (!AuthSchema.STATE_ACTIVE.equals(row.state())) {
                throw new AuthenticationFailed("AUTH_ACCOUNT_DISABLED");
            }
            userId = row.userId();
            displayName = row.displayName();
            // 每次登录同步显示名和邮箱（默认开，docs/25 §3.4）
            if (provider.provision().syncProfileOrDefault()) {
                String nextName = identity.displayName() == null || identity.displayName().isBlank()
                        ? row.displayName() : identity.displayName().trim();
                String nextEmail = email == null || email.isBlank() ? row.contactEmail() : email.trim();
                if (!Objects.equals(nextName, row.displayName())
                        || !Objects.equals(nextEmail, row.contactEmail())) {
                    jdbcTemplate.update("UPDATE " + AuthSchema.TABLE_USER_ACCOUNT
                                    + " SET display_name = ?, contact_email = ? WHERE id = ?",
                            nextName, nextEmail, userId.toBytes());
                }
                displayName = nextName;
                email = nextEmail;
            }
        } else {
            if (!provider.provision().autoCreateOrDefault()) {
                // 没有账号且未开自动创建：拒绝，登录页提示联系管理员（docs/25 §3.4）
                throw new AuthenticationFailed("AUTH_NO_ACCOUNT");
            }
            // 并发首登时身份行的 UNIQUE(issuer,subject) 兜底：撞键说明对方已建号，回查复用
            try {
                userId = provisioning.provisionExternalAccount(provider.issuer(), identity.subject(),
                        identity.displayName(), email, provider.provision());
                displayName = identity.displayName() == null || identity.displayName().isBlank()
                        ? identity.subject() : identity.displayName().trim();
            } catch (DuplicateKeyException e) {
                AccountRow row = findAccount(provider.issuer(), identity.subject())
                        .orElseThrow(() -> e);
                userId = row.userId();
                displayName = row.displayName();
            }
            provisioned = true;
            auditRecorder.record(null, ACTION_AUTO_PROVISION, Effect.ALLOW, REASON_AUTO_PROVISIONED,
                    userId, "user", userId);
        }
        // 审计 auth.login（签发方语义由 action 上的登录方式上下文体现），actorId=真实用户
        auditRecorder.record(null, AuthSchema.ACTION_AUTH_LOGIN, Effect.ALLOW, REASON_LOGIN_OK,
                userId, null, null);
        // 会话建立与本地登录同一套（轮换会话、写安全上下文、登记会话）
        sessions.establish(request, response, userId, identity.subject(), displayName, false);
        return new LoginResult(userId, identity.subject(), displayName, provisioned);
    }

    // ------------------------------------------------------------------
    // 测试连接（docs/25 §4.4：不落库、不存测试账号、不回令牌，审计只记结论）
    // ------------------------------------------------------------------

    /** 测试步骤。 */
    public record TestStep(String label, long ms, Integer status) {
    }

    /**
     * 测试结果：每一步的耗时与读到的账号标识、显示名、邮箱；令牌不返回。
     *
     * @param msg 失败说明（审计用，不显示给登录的人）
     */
    public record TestOutcome(boolean ok, List<TestStep> steps, String subject, String displayName,
            String email, String msg) {
    }

    /**
     * 用请求体里的配置现场测一次（docs/25 §4.4）：CUSTOM_HTTP 走「登录接口 → 用户信息接口」两步；
     * OIDC 只做发现文档一步（授权码流程需要浏览器跳转，无法现场测）。不落库、不写日志。
     */
    public TestOutcome test(String kind, JsonNode configJson, String secret, String username, String password) {
        ProviderConfig config = providers.parseAndValidate(kind, configJson);
        long start = System.nanoTime();
        if (config instanceof OidcConfig oidcConfig) {
            try {
                new OidcConnector(oidcConfig, secret, objectMapper).discover();
                return new TestOutcome(true, List.of(new TestStep("发现文档", elapsedMs(start), 200)),
                        null, null, null, null);
            } catch (AuthenticationFailed e) {
                return new TestOutcome(false,
                        List.of(new TestStep("发现文档", elapsedMs(start), statusOf(e))), null, null, null,
                        "对方不可用或发现文档不符合规范");
            }
        }
        CustomHttpConfig httpConfig = (CustomHttpConfig) config;
        CustomHttpConnector connector = new CustomHttpConnector(httpConfig, objectMapper);
        char[] credential = password == null ? new char[0] : password.toCharArray();
        try {
            long loginStart = System.nanoTime();
            CustomHttpConnector.LoginOutcome outcome = connector.login("test", username, credential);
            TestStep loginStep = new TestStep("登录接口", elapsedMs(loginStart), 200);
            if (httpConfig.subjectFromInputOrDefault()) {
                // 账号标识取登录输入的账号（对方只回令牌）：不调用户信息接口
                ExternalIdentity identity = connector.mapIdentity("test", null, username);
                return new TestOutcome(true, List.of(loginStep), identity.subject(), identity.displayName(),
                        identity.email(), null);
            }
            if (httpConfig.userInfo() == null) {
                // 没有配置用户信息接口：账号标识直接从登录响应读
                ExternalIdentity identity = connector.mapIdentity("test", outcome.root(), username);
                return new TestOutcome(true, List.of(loginStep), identity.subject(), identity.displayName(),
                        identity.email(), null);
            }
            long infoStart = System.nanoTime();
            JsonNode info = connector.fetchUserInfo(outcome.token());
            TestStep infoStep = new TestStep("用户信息接口", elapsedMs(infoStart), 200);
            ExternalIdentity identity = connector.mapIdentity("test", info, username);
            return new TestOutcome(true, List.of(loginStep, infoStep), identity.subject(), identity.displayName(),
                    identity.email(), null);
        } catch (AuthenticationFailed e) {
            return new TestOutcome(false,
                    List.of(new TestStep("登录接口", elapsedMs(start), statusOf(e))), null, null, null,
                    e.reasonCode().equals(REASON_REJECTED) ? "对方拒绝了登录（账号、密码或成功条件不满足）"
                            : "对方不可用或返回不符合配置");
        } finally {
            // 测试账号的密码同样只在内存走一趟（docs/25 §4.5：测试时也不保存）
            java.util.Arrays.fill(credential, '\0');
        }
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private LoginProviderService.ProviderRecord requireEnabledProvider(String code) {
        return providers.findEnabledByCode(code)
                .orElseThrow(() -> new AuthenticationFailed(REASON_PROVIDER_UNKNOWN));
    }

    /** 组装 OIDC 连接器：解出信封加密的客户端密钥（主密钥未配置时按不可用拒绝）。 */
    private Optional<OidcConnector> newOidcConnector(LoginProviderService.ProviderRecord provider) {
        if (!(providers.typedConfig(provider) instanceof OidcConfig config)) {
            return Optional.empty();
        }
        String secret;
        try {
            secret = providers.decryptSecret(provider.secretEnc());
        } catch (IllegalStateException e) {
            throw new AuthenticationFailed(REASON_UNAVAILABLE);
        }
        return Optional.of(new OidcConnector(config, secret, objectMapper));
    }

    private void onLoginFailure(String rateKey, String clientIp, String code, String username,
            AuthenticationFailed failure) {
        rateLimiter.recordFailure(rateKey, clientIp);
        // 已绑定的账号用真实 userId；未绑定的由记录器派生确定性占位主体（不落原输入）
        ObjectId actorId = null;
        String subjectForAudit = null;
        if (username != null) {
            actorId = findAccount(LoginProviderService.ISSUER_PREFIX + code, username)
                    .map(AccountRow::userId).orElse(null);
            subjectForAudit = code + ":" + username;
        }
        auditRecorder.recordForSubject(null, AuthSchema.ACTION_AUTH_LOGIN, Effect.DENY, failure.reasonCode(),
                actorId, subjectForAudit, null, null);
        if (log.isDebugEnabled()) {
            // 失败细节只进调试日志（原因码），不含凭据
            log.debug("第三方登录失败 provider={} reason={}", code, failure.reasonCode());
        }
    }

    private Optional<AccountRow> findAccount(String issuer, String subject) {
        List<AccountRow> rows = jdbcTemplate.query(SELECT_ACCOUNT_BY_EXTERNAL_IDENTITY,
                (rs, i) -> new AccountRow(ObjectId.fromBytes(rs.getBytes("id")), rs.getString("display_name"),
                        rs.getString("state"), rs.getString("contact_email")),
                issuer, subject);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** 限速与审计的账号维度：provider code + ':' + 输入的账号（docs/25 §4.4）。 */
    private static String rateKey(String code, String username) {
        return code + ":" + (username == null ? "" : username);
    }

    /** 由当前请求拼回调地址（容器在 forward-headers-strategy 配置后改写 scheme/host/port）。 */
    private static String redirectUri(HttpServletRequest request, String code) {
        String scheme = request.getScheme();
        String serverName = request.getServerName();
        int port = request.getServerPort();
        StringBuilder uri = new StringBuilder().append(scheme).append("://").append(serverName);
        boolean defaultPort = ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
        if (!defaultPort) {
            uri.append(':').append(port);
        }
        return uri.append("/api/v1/auth/providers/").append(code).append("/callback").toString();
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private static Integer statusOf(AuthenticationFailed failure) {
        return failure.reasonCode().equals(REASON_REJECTED) ? 401 : 503;
    }

    /** 已绑定的外部账号行。 */
    private record AccountRow(ObjectId userId, String displayName, String state, String contactEmail) {
    }

    /** 登录结果（控制器转 MeResponse）。 */
    public record LoginResult(ObjectId userId, String username, String displayName, boolean provisioned) {
    }
}
