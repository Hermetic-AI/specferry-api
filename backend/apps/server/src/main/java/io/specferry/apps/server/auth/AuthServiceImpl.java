package io.specferry.apps.server.auth;

import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.AuthenticationFailed;
import io.specferry.core.policy.Effect;
import io.specferry.core.policy.IdentityProvider;
import io.specferry.core.policy.LoginContext;
import io.specferry.core.policy.VerifiedIdentity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.Objects;

/**
 * {@link AuthService} 实现：限速检查 → 本地身份认证 → 失败限速与审计 → 成功清零并审计。
 *
 * <p>登录失败审计先经 {@link UserDirectory#byUsername} 回查真实主体；账号不存在时把登录名交给
 * 审计记录器派生确定性占位主体（不暴露原用户名，见 {@code JdbcAuthAuditRecorder}），保证未知
 * 用户名的失败也能落审计。不做组件扫描注册，由 {@code AuthAutoConfiguration} 装配（依赖
 * JdbcTemplate 支撑的端口）。
 */
public class AuthServiceImpl implements AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthServiceImpl.class);

    /** 登录成功与各类失败原因写入审计的 reason_code。 */
    static final String REASON_LOGIN_OK = "AUTH_OK";

    private final IdentityProvider identityProvider;

    private final UserDirectory userDirectory;

    private final LoginRateLimiter rateLimiter;

    private final AuthAuditRecorder auditRecorder;

    public AuthServiceImpl(IdentityProvider identityProvider, UserDirectory userDirectory,
            LoginRateLimiter rateLimiter, AuthAuditRecorder auditRecorder) {
        this.identityProvider = Objects.requireNonNull(identityProvider, "identityProvider must not be null");
        this.userDirectory = Objects.requireNonNull(userDirectory, "userDirectory must not be null");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
    }

    @Override
    public LoginResult login(String username, String password, String clientIp) {
        rateLimiter.checkNotLocked(username, clientIp);
        char[] credential = password == null ? new char[0] : password.toCharArray();
        LoginContext context = new LoginContext(AuthSchema.ISSUER_LOCAL, username, credential);
        try {
            VerifiedIdentity identity = identityProvider.authenticate(context);
            return onLoginSuccess(username, identity, clientIp);
        } catch (AuthenticationFailed e) {
            onLoginFailure(username, clientIp, e);
            throw e;
        } finally {
            // 凭据只保留在内存，用完即抹（LoginContext 契约）
            Arrays.fill(credential, '\0');
            context.destroy();
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.specferry.apps.server.service.impl.WorkspaceManagementService workspaces;

    private LoginResult onLoginSuccess(String username, VerifiedIdentity identity, String clientIp) {
        if (workspaces != null) workspaces.ensurePersonalSpace(username);
        rateLimiter.recordSuccess(username, clientIp);
        UserDirectory.UserRecord record = userDirectory.requireByUsername(username);
        auditRecorder.record(null, AuthSchema.ACTION_AUTH_LOGIN, Effect.ALLOW, REASON_LOGIN_OK,
                identity.userId(), null, null);
        return new LoginResult(identity.userId(), username, record.displayName(), record.mustChangePassword());
    }

    private void onLoginFailure(String username, String clientIp, AuthenticationFailed failure) {
        rateLimiter.recordFailure(username, clientIp);
        // 已知用户用真实 userId；未知用户名由记录器派生确定性占位主体（不落原用户名）
        ObjectId actorId = userDirectory.byUsername(username)
                .map(UserDirectory.UserRecord::userId)
                .orElse(null);
        auditRecorder.recordForSubject(null, AuthSchema.ACTION_AUTH_LOGIN, Effect.DENY,
                failure.reasonCode(), actorId, username, null, null);
        log.debug("登录失败 subject={} reason={}", username, failure.reasonCode());
    }
}
