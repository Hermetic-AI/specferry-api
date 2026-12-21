package io.specferry.apps.server.auth.external;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.specferry.apps.server.auth.AuthAuditRecorder;
import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.apps.server.crypto.EnvelopeCryptoService;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.InstanceUserNotFoundException;
import io.specferry.apps.server.service.LoginProviderConflictException;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Effect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 登录方式管理（docs/25 §4.2 第一批）：{@code login_provider} 的增删改查、配置校验、客户端密钥
 * 加解密。管理端改动后连接器配置缓存整体失效。
 *
 * <ul>
 *   <li>客户端密钥是 {@link EnvelopeCryptoService} 的第一个使用方：主密钥未配置时保存含密钥的
 *       配置会得到明确的 422，不会悄悄存成明文；自定义登录接口通常没有密钥，不受影响。</li>
 *   <li>密钥只写不解：读接口只返回 {@code secretSet}，不返回密文或明文；修改不带 secret 表示保持不变。</li>
 *   <li>删除保护：已有账号用这种方式登录过（identity 里存在 {@code provider:<code>}）时拒绝（409），
 *       只能停用——这些账号没有本地密码，删掉配置后它们既登不了，也没法重置密码。</li>
 *   <li>{@code managed_by=FILE}（部署配置预置）只允许停用/启用，不允许改删（409）。</li>
 * </ul>
 */
public class LoginProviderService {

    private static final Logger log = LoggerFactory.getLogger(LoginProviderService.class);

    /** 登录方式平台侧身份签发方前缀：identity.issuer = provider:<code>（docs/25 §3.4）。 */
    public static final String ISSUER_PREFIX = "provider:";

    public static final String MANAGED_BY_PAGE = "PAGE";
    public static final String MANAGED_BY_FILE = "FILE";

    /** 标识约束：路径片段安全字符，2–32 位；创建后不可改。 */
    private static final String CODE_PATTERN = "[a-zA-Z0-9][a-zA-Z0-9_-]{1,31}";

    /** 云厂商元数据地址默认拒绝（docs/25 §4.5）；内网地址是常态，不禁私网。 */
    private static final Set<String> METADATA_HOSTS = Set.of("169.254.169.254", "metadata.google.internal");

    private static final String INSERT_SQL =
            "INSERT INTO " + AuthSchema.TABLE_LOGIN_PROVIDER + "(id, code, kind, display_name, enabled, sort_order,"
                    + " config_json, secret_enc, provision_json, managed_by, created_by, created_at, updated_by,"
                    + " updated_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(6), ?, UTC_TIMESTAMP(6))";

    private static final String UPDATE_SQL =
            "UPDATE " + AuthSchema.TABLE_LOGIN_PROVIDER + " SET display_name = ?, enabled = ?, sort_order = ?,"
                    + " config_json = ?, secret_enc = ?, provision_json = ?, updated_by = ?,"
                    + " updated_at = UTC_TIMESTAMP(6) WHERE id = ?";

    private static final String UPDATE_ENABLED_SQL =
            "UPDATE " + AuthSchema.TABLE_LOGIN_PROVIDER + " SET enabled = ?, updated_by = ?,"
                    + " updated_at = UTC_TIMESTAMP(6) WHERE id = ?";

    private static final String DELETE_SQL = "DELETE FROM " + AuthSchema.TABLE_LOGIN_PROVIDER + " WHERE id = ?";

    private static final String SELECT_ALL =
            "SELECT id, code, kind, display_name, enabled, sort_order, config_json, secret_enc, provision_json,"
                    + " managed_by FROM " + AuthSchema.TABLE_LOGIN_PROVIDER + " ORDER BY sort_order, code";

    private static final String SELECT_BY_CODE =
            "SELECT id, code, kind, display_name, enabled, sort_order, config_json, secret_enc, provision_json,"
                    + " managed_by FROM " + AuthSchema.TABLE_LOGIN_PROVIDER + " WHERE code = ?";

    private static final String SELECT_BY_ID =
            "SELECT id, code, kind, display_name, enabled, sort_order, config_json, secret_enc, provision_json,"
                    + " managed_by FROM " + AuthSchema.TABLE_LOGIN_PROVIDER + " WHERE id = ?";

    private static final String COUNT_USERS =
            "SELECT COUNT(*) FROM " + AuthSchema.TABLE_IDENTITY + " WHERE issuer = ?";

    private final JdbcTemplate jdbcTemplate;

    private final ObjectMapper objectMapper;

    private final EnvelopeCryptoService crypto;

    private final AuthAuditRecorder auditRecorder;

    /** 平台对外地址（specferry.public-url）：用于拒绝指向平台自己的第三方地址（docs/25 §4.5）。 */
    private final String publicUrl;

    /** 启用登录方式的读取缓存（按 code），管理端任何写操作后整体失效。 */
    private final Map<String, Optional<ProviderRecord>> enabledCache = new ConcurrentHashMap<>();

    public LoginProviderService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper, EnvelopeCryptoService crypto,
            AuthAuditRecorder auditRecorder, @Value("${specferry.public-url:}") String publicUrl) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.crypto = crypto;
        this.auditRecorder = auditRecorder;
        this.publicUrl = publicUrl == null ? "" : publicUrl.trim();
    }

    // ------------------------------------------------------------------
    // 读取
    // ------------------------------------------------------------------

    /** 管理端列表：不回 secret（只回 secretSet），带绑定账号数。lastLoginAt 暂不回（可从审计查询，后续补）。 */
    public List<ProviderView> list() {
        return jdbcTemplate.query(SELECT_ALL, (rs, i) -> {
            ProviderRecord record = mapRow(rs);
            return toView(record);
        });
    }

    /** 登录页入口（匿名 /meta 用）：只列已启用的，按 sort_order、code 排序。 */
    public List<ProviderEntry> listEnabled() {
        return jdbcTemplate.query(
                "SELECT code, kind, display_name FROM " + AuthSchema.TABLE_LOGIN_PROVIDER
                        + " WHERE enabled = TRUE ORDER BY sort_order, code",
                (rs, i) -> new ProviderEntry(rs.getString("code"), rs.getString("kind"),
                        rs.getString("display_name")));
    }

    /** 按标识找已启用的登录方式（登录路径，走缓存）。 */
    public Optional<ProviderRecord> findEnabledByCode(String code) {
        return enabledCache.computeIfAbsent(code, key -> findRows(SELECT_BY_CODE, key)
                .filter(r -> r.enabled()));
    }

    /** 按标识找登录方式（不限启用状态）。 */
    public Optional<ProviderRecord> findByCode(String code) {
        return findRows(SELECT_BY_CODE, code);
    }

    /** 按 ID 找登录方式。 */
    public Optional<ProviderRecord> findById(ObjectId id) {
        return findRows(SELECT_BY_ID, id.toBytes());
    }

    /** 用这种方式登录过的账号数（identity WHERE issuer='provider:'+code）。 */
    public long countBoundUsers(ProviderRecord record) {
        Long count = jdbcTemplate.queryForObject(COUNT_USERS, Long.class, record.issuer());
        return count == null ? 0L : count;
    }

    private Optional<ProviderRecord> findRows(String sql, Object arg) {
        List<ProviderRecord> rows = jdbcTemplate.query(sql, (rs, i) -> mapRow(rs), arg);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    // ------------------------------------------------------------------
    // 管理端写入
    // ------------------------------------------------------------------

    /**
     * 新建登录方式。code 唯一，创建后不可改；含 secret 而 OIDC 需要且主密钥未配置时给出 422 明确提示。
     */
    @Transactional(rollbackFor = Exception.class)
    public ProviderView create(CreateRequest request, ObjectId actorId) {
        String code = request.code() == null ? "" : request.code().trim();
        if (!code.matches(CODE_PATTERN)) {
            throw new ChangeValidationException("code", "标识限 2–32 位字母、数字、下划线或短横线，字母开头");
        }
        if (findByCode(code).isPresent()) {
            throw new LoginProviderConflictException("标识 " + code + " 已存在");
        }
        ProviderConfig config = parseAndValidate(request.kind(), request.config());
        ProvisionConfig provision = parseProvision(request.provision());
        String secretEnc = encryptSecret(request.secret());
        ObjectId id = ObjectId.newId();
        boolean enabled = request.enabled() != null && request.enabled();
        jdbcTemplate.update(INSERT_SQL, id.toBytes(), code, config.kind(), displayName(request.displayName()),
                enabled, 0, toJson(config), secretEnc, toJson(provision), MANAGED_BY_PAGE,
                actorId == null ? null : actorId.toBytes(), actorId == null ? null : actorId.toBytes());
        invalidateCache();
        audit(id, "login_provider.create", "LOGIN_PROVIDER_CREATED", actorId);
        return findById(id).map(this::toView).orElseThrow();
    }

    /**
     * 修改登录方式：不带 secret 表示保持不变；code/kind 不可改；FILE 预置的不允许修改（只能停用/启用）。
     */
    @Transactional(rollbackFor = Exception.class)
    public ProviderView update(ObjectId id, UpdateRequest request, ObjectId actorId) {
        ProviderRecord existing = require(id);
        if (existing.fileManaged()) {
            throw new LoginProviderConflictException("由部署配置维护的登录方式只能在页面上停用或启用");
        }
        ProviderConfig config = parseAndValidate(request.kind() == null ? existing.kind() : request.kind(),
                request.config() == null ? null : request.config());
        if (!config.kind().equals(existing.kind())) {
            throw new ChangeValidationException("kind", "类型创建后不可修改");
        }
        ProvisionConfig provision = parseProvision(request.provision());
        String secretEnc = request.secret() == null || request.secret().isBlank()
                ? existing.secretEnc() : encryptSecret(request.secret());
        jdbcTemplate.update(UPDATE_SQL, displayName(request.displayName() == null
                        ? existing.displayName() : request.displayName()),
                request.enabled() == null ? existing.enabled() : request.enabled(), existing.sortOrder(),
                toJson(config), secretEnc, toJson(provision),
                actorId == null ? null : actorId.toBytes(), id.toBytes());
        invalidateCache();
        audit(id, "login_provider.update", "LOGIN_PROVIDER_UPDATED", actorId);
        return findById(id).map(this::toView).orElseThrow();
    }

    /**
     * 停用或启用（docs/25 §4.4）：停用只影响后续登录，已登录的账号不受影响。FILE 预置的也允许。
     */
    @Transactional(rollbackFor = Exception.class)
    public void changeState(ObjectId id, boolean enabled, ObjectId actorId) {
        ProviderRecord existing = require(id);
        if (existing.enabled() == enabled) {
            return;
        }
        jdbcTemplate.update(UPDATE_ENABLED_SQL, enabled, actorId == null ? null : actorId.toBytes(), id.toBytes());
        invalidateCache();
        audit(id, enabled ? "login_provider.enable" : "login_provider.disable",
                enabled ? "LOGIN_PROVIDER_ENABLED" : "LOGIN_PROVIDER_DISABLED", actorId);
    }

    /**
     * 删除：FILE 预置的拒绝；已有账号绑定（identity.provider:<code>）的拒绝——只能停用。
     */
    @Transactional(rollbackFor = Exception.class)
    public void delete(ObjectId id, ObjectId actorId) {
        ProviderRecord existing = require(id);
        if (existing.fileManaged()) {
            throw new LoginProviderConflictException("由部署配置维护的登录方式不能删除");
        }
        long users = countBoundUsers(existing);
        if (users > 0) {
            throw new LoginProviderConflictException("已有 " + users + " 个账号用这种方式登录过，只能停用");
        }
        jdbcTemplate.update(DELETE_SQL, id.toBytes());
        invalidateCache();
        audit(id, "login_provider.delete", "LOGIN_PROVIDER_DELETED", actorId);
    }

    /** 前端渲染用能力清单（docs/25 §4.3）：不写死在前端。 */
    public Capabilities capabilities() {
        return new Capabilities(
                List.of(CustomHttpConfig.KIND, OidcConfig.KIND),
                List.of(CustomHttpConfig.ValueFrom.values()),
                List.of(CustomHttpConfig.TokenIn.values()),
                List.of("JSON", "FORM"));
    }

    // ------------------------------------------------------------------
    // 解析与校验（管理端与部署配置导入共用）
    // ------------------------------------------------------------------

    /** 按 kind 解析配置 JSON 并做完整校验；不合法抛 422（VALIDATION_FAILED + 字段）。 */
    public ProviderConfig parseAndValidate(String kind, JsonNode configJson) {
        if (configJson == null || configJson.isNull() || configJson.isEmpty()) {
            throw new ChangeValidationException("config", "接口配置不能为空");
        }
        return switch (kind == null ? "" : kind.toUpperCase(Locale.ROOT)) {
            case CustomHttpConfig.KIND -> validateCustomHttp(fromTree(configJson, CustomHttpConfig.class));
            case OidcConfig.KIND -> validateOidc(fromTree(configJson, OidcConfig.class));
            default -> throw new ChangeValidationException("kind", "类型只能是 CUSTOM_HTTP 或 OIDC");
        };
    }

    /** 解析新用户默认设置；缺省为「自动创建、同步资料、不加入空间」。 */
    public ProvisionConfig parseProvision(JsonNode provisionJson) {
        if (provisionJson == null || provisionJson.isNull()) {
            return ProvisionConfig.defaults();
        }
        try {
            ProvisionConfig provision = objectMapper.treeToValue(provisionJson, ProvisionConfig.class);
            return provision == null ? ProvisionConfig.defaults() : provision;
        } catch (Exception e) {
            throw new ChangeValidationException("provision", "新用户默认设置无法解析");
        }
    }

    private CustomHttpConfig validateCustomHttp(CustomHttpConfig config) {
        checkExternalUrl(config.login().url(), "config.login.url");
        String method = config.login().methodOrDefault();
        if (!method.equals("POST") && !method.equals("GET")) {
            throw new ChangeValidationException("config.login.method", "登录请求方法只支持 GET 或 POST");
        }
        String contentType = config.login().contentTypeOrDefault();
        if (!contentType.equals("JSON") && !contentType.equals("FORM")) {
            throw new ChangeValidationException("config.login.contentType", "内容格式只支持 JSON 或 FORM");
        }
        List<CustomHttpConfig.InputField> fields = config.login().fields();
        if (fields == null || fields.isEmpty()) {
            throw new ChangeValidationException("config.login.fields", "至少配置一个请求字段");
        }
        Set<String> names = new HashSet<>();
        for (CustomHttpConfig.InputField field : fields) {
            if (field.name() == null || field.name().isBlank()) {
                throw new ChangeValidationException("config.login.fields", "请求字段缺少字段名");
            }
            if (!names.add(field.name())) {
                throw new ChangeValidationException("config.login.fields", "请求字段重名：" + field.name());
            }
            if (field.from() == null) {
                throw new ChangeValidationException("config.login.fields",
                        "字段 " + field.name() + " 缺少取值来源");
            }
            if (field.requiresValue() && (field.value() == null || field.value().isBlank())) {
                throw new ChangeValidationException("config.login.fields",
                        "固定值字段 " + field.name() + " 缺少 value");
            }
        }
        if (isBlank(config.success().path())) {
            throw new ChangeValidationException("config.success.path", "成功条件缺少判定字段");
        }
        if (config.success().equals() == null || config.success().equals().isEmpty()) {
            throw new ChangeValidationException("config.success.equals", "成功条件缺少期望值");
        }
        boolean needsToken = config.userInfo() != null;
        if (needsToken) {
            if (config.token() == null || isBlank(config.token().path())) {
                throw new ChangeValidationException("config.token.path", "配置了用户信息接口时必须提供令牌字段");
            }
            checkExternalUrl(config.userInfo().url(), "config.userInfo.url");
            String infoMethod = config.userInfo().methodOrDefault();
            if (!infoMethod.equals("GET") && !infoMethod.equals("POST")) {
                throw new ChangeValidationException("config.userInfo.method", "用户信息请求方法只支持 GET 或 POST");
            }
        }
        if (!needsToken && !config.subjectFromInputOrDefault() && isBlank(config.mapping().subject())) {
            throw new ChangeValidationException("config.mapping.subject",
                    "没有用户信息接口时，登录响应的映射必须提供账号标识路径");
        }
        return config;
    }

    private OidcConfig validateOidc(OidcConfig config) {
        checkExternalUrl(withoutTrailingSlash(config.issuer()), "config.issuer");
        if (isBlank(config.clientId())) {
            throw new ChangeValidationException("config.clientId", "客户端标识不能为空");
        }
        return config;
    }

    /** 对方地址约束（docs/25 §4.5）：只允许 http/https，不能指向平台自己，默认拒绝云厂商元数据地址。 */
    private void checkExternalUrl(String value, String field) {
        if (isBlank(value)) {
            throw new ChangeValidationException(field, "地址不能为空");
        }
        URI uri;
        try {
            uri = URI.create(value.trim());
        } catch (IllegalArgumentException e) {
            throw new ChangeValidationException(field, "地址格式非法");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new ChangeValidationException(field, "只允许 http 和 https 地址");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isEmpty()) {
            throw new ChangeValidationException(field, "地址缺少主机名");
        }
        if (METADATA_HOSTS.contains(host)) {
            throw new ChangeValidationException(field, "不允许指向云厂商元数据地址");
        }
        if (!publicUrl.isEmpty()) {
            URI self;
            try {
                self = URI.create(publicUrl);
            } catch (IllegalArgumentException e) {
                return;
            }
            String selfHost = self.getHost() == null ? "" : self.getHost().toLowerCase(Locale.ROOT);
            int selfPort = self.getPort() == -1
                    ? ("https".equalsIgnoreCase(self.getScheme()) ? 443 : 80) : self.getPort();
            int targetPort = uri.getPort() == -1 ? ("https".equals(scheme) ? 443 : 80) : uri.getPort();
            if (host.equals(selfHost) && targetPort == selfPort) {
                throw new ChangeValidationException(field, "不能指向平台自己");
            }
        }
    }

    // ------------------------------------------------------------------
    // 密钥
    // ------------------------------------------------------------------

    /** 加密客户端密钥；主密钥未配置时转成明确的 422（docs/25 §4.1：不悄悄存成明文）。 */
    private String encryptSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            return null;
        }
        if (crypto == null) {
            throw new ChangeValidationException("secret", "信封加密主密钥未配置，无法保存客户端密钥");
        }
        try {
            return crypto.encrypt(secret.trim().getBytes(StandardCharsets.UTF_8));
        } catch (IllegalStateException e) {
            throw new ChangeValidationException("secret", "信封加密主密钥未配置，无法保存客户端密钥");
        }
    }

    /** 解出客户端密钥（仅 OIDC 令牌交换时在内存使用，不回显、不落日志）。 */
    public String decryptSecret(String secretEnc) {
        if (secretEnc == null || secretEnc.isBlank()) {
            return null;
        }
        if (crypto == null) {
            throw new IllegalStateException("信封加密主密钥未配置，无法读取客户端密钥");
        }
        return new String(crypto.decrypt(secretEnc), StandardCharsets.UTF_8);
    }

    /** 部署配置导入的密钥加密：主密钥未配置时抛出带明确提示的异常（由导入器记日志跳过）。 */
    public String encryptForImport(String secret) {
        if (secret == null || secret.isBlank()) {
            return null;
        }
        if (crypto == null) {
            throw new IllegalStateException("信封加密主密钥未配置（specferry.crypto.master-key），无法保存客户端密钥");
        }
        return crypto.encrypt(secret.getBytes(StandardCharsets.UTF_8));
    }

    /** 序列化新用户默认设置（部署配置导入用）。 */
    public String serializeProvision(ProvisionConfig provision) {
        return toJson(provision == null ? ProvisionConfig.defaults() : provision);
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private ProviderRecord mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ProviderRecord(
                ObjectId.fromBytes(rs.getBytes("id")),
                rs.getString("code"),
                rs.getString("kind"),
                rs.getString("display_name"),
                rs.getBoolean("enabled"),
                rs.getInt("sort_order"),
                parseJson(rs.getString("config_json")),
                rs.getString("secret_enc"),
                parseProvisionQuietly(rs.getString("provision_json")),
                rs.getString("managed_by"));
    }

    private JsonNode parseJson(String json) {
        try {
            return objectMapper.readTree(json == null || json.isBlank() ? "{}" : json);
        } catch (Exception e) {
            throw new IllegalStateException("登录方式配置损坏（config_json 无法解析）", e);
        }
    }

    private ProvisionConfig parseProvisionQuietly(String json) {
        if (json == null || json.isBlank()) {
            return ProvisionConfig.defaults();
        }
        try {
            ProvisionConfig provision = objectMapper.readValue(json, ProvisionConfig.class);
            return provision == null ? ProvisionConfig.defaults() : provision;
        } catch (Exception e) {
            log.warn("provision_json 无法解析，回退默认设置");
            return ProvisionConfig.defaults();
        }
    }

    private <T> T fromTree(JsonNode json, Class<T> type) {
        try {
            return objectMapper.treeToValue(json, type);
        } catch (Exception e) {
            throw new ChangeValidationException("config", "接口配置无法解析：" + e.getMessage());
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("配置序列化失败", e);
        }
    }

    private ProviderRecord require(ObjectId id) {
        return findById(id).orElseThrow(() -> new InstanceUserNotFoundException("登录方式不存在"));
    }

    private void invalidateCache() {
        enabledCache.clear();
    }

    private void audit(ObjectId providerId, String action, String reasonCode, ObjectId actorId) {
        if (auditRecorder != null && actorId != null) {
            auditRecorder.record(null, action, Effect.ALLOW, reasonCode, actorId, "login_provider", providerId);
        }
    }

    private ProviderView toView(ProviderRecord record) {
        return new ProviderView(record.id().value(), record.code(), record.kind(), record.displayName(),
                record.enabled(), record.managedBy(), record.provision(), countBoundUsers(record),
                null, record.secretEnc() != null && !record.secretEnc().isBlank());
    }

    private static String displayName(String value) {
        String name = value == null ? "" : value.trim();
        if (name.isEmpty() || name.length() > 64) {
            throw new ChangeValidationException("displayName", "显示名须为 1–64 个字符");
        }
        return name;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String withoutTrailingSlash(String url) {
        String trimmed = url == null ? "" : url.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    // ------------------------------------------------------------------
    // 记录
    // ------------------------------------------------------------------

    /**
     * 登录方式行记录。
     *
     * @param id        行 ID
     * @param code      路径标识，创建后不可改
     * @param kind      CUSTOM_HTTP / OIDC
     * @param enabled   是否启用
     * @param config    已解析的接口配置
     * @param secretEnc 信封加密密文（可能为 null）
     * @param provision 新用户默认设置
     * @param managedBy PAGE / FILE
     */
    public record ProviderRecord(ObjectId id, String code, String kind, String displayName, boolean enabled,
            int sortOrder, JsonNode config, String secretEnc, ProvisionConfig provision, String managedBy) {

        /** identity.issuer 里对应的签发方：provider:&lt;code&gt;。 */
        public String issuer() {
            return ISSUER_PREFIX + code;
        }

        /** 是否由部署配置预置（页面上只读，只能停用/启用）。 */
        public boolean fileManaged() {
            return MANAGED_BY_FILE.equals(managedBy);
        }
    }

    /** 解析行为具体类型的配置（连接器用）；用服务共享的 ObjectMapper，避免每次新建。 */
    public ProviderConfig typedConfig(ProviderRecord record) {
        return switch (record.kind()) {
            case CustomHttpConfig.KIND -> parseConfig(record.config(), CustomHttpConfig.class);
            case OidcConfig.KIND -> parseConfig(record.config(), OidcConfig.class);
            default -> throw new IllegalStateException("未知登录方式类型: " + record.kind());
        };
    }

    private <T extends ProviderConfig> T parseConfig(JsonNode json, Class<T> type) {
        try {
            return objectMapper.treeToValue(json, type);
        } catch (Exception e) {
            throw new IllegalStateException("登录方式配置损坏（" + type.getSimpleName() + " 无法解析）", e);
        }
    }

    /**
     * 管理端列表/详情视图（前后端契约，docs/25 §4.3）：不回 secret，只回 secretSet。
     *
     * @param lastLoginAt 最近一次用这种方式登录的时间，暂不回（可从审计查询，先固定 null）
     */
    public record ProviderView(String id, String code, String kind, String displayName, boolean enabled,
            String managedBy, ProvisionConfig provision, long users, Object lastLoginAt, boolean secretSet) {
    }

    /** 登录页入口条目（/meta 的 loginProviders）。 */
    public record ProviderEntry(String code, String kind, String displayName) {
    }

    /** 能力清单：可用类型、请求字段取值来源、令牌放置方式与内容格式，前端据此渲染，不写死选项。 */
    public record Capabilities(List<String> kinds, List<CustomHttpConfig.ValueFrom> fieldSources,
            List<CustomHttpConfig.TokenIn> tokenPlacements, List<String> contentTypes) {
    }

    /** 新建入参（前后端契约）：{code, kind, displayName, enabled?, config, secret?, provision}。 */
    public record CreateRequest(String code, String kind, String displayName, Boolean enabled,
            JsonNode config, String secret, JsonNode provision) {
    }

    /** 修改入参：不带 secret 表示保持不变；code 不可改。 */
    public record UpdateRequest(String kind, String displayName, Boolean enabled,
            JsonNode config, String secret, JsonNode provision) {
    }

    /** 部署配置导入的一条预置（docs/25 §4.4）：字段已由导入器解析与校验。 */
    public record FilePreset(String code, String kind, String displayName, boolean enabled, int sortOrder,
            String configJson, String secretEnc, String provisionJson) {
    }

    /**
     * 部署配置预置导入（docs/25 §4.4，FILE）：按 code 幂等 upsert。页面上同标识的 PAGE 行不覆盖
     * （记日志跳过）；FILE 行每次启动以部署配置为准。
     */
    @Transactional(rollbackFor = Exception.class)
    public void importFilePreset(FilePreset preset) {
        Optional<ProviderRecord> existing = findByCode(preset.code());
        if (existing.isPresent()) {
            ProviderRecord record = existing.get();
            if (!record.fileManaged()) {
                log.warn("部署配置里的登录方式 {} 与页面上同标识的登录方式冲突，已跳过导入", preset.code());
                return;
            }
            jdbcTemplate.update(UPDATE_SQL, preset.displayName(), preset.enabled(), preset.sortOrder(),
                    preset.configJson(), preset.secretEnc(), preset.provisionJson(), null, record.id().toBytes());
        } else {
            jdbcTemplate.update(INSERT_SQL, ObjectId.newId().toBytes(), preset.code(), preset.kind(),
                    preset.displayName(), preset.enabled(), preset.sortOrder(), preset.configJson(),
                    preset.secretEnc(), preset.provisionJson(), MANAGED_BY_FILE, null, null);
        }
        invalidateCache();
    }
}
