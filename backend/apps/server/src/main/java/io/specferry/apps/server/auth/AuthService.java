package io.specferry.apps.server.auth;

import io.specferry.core.model.ObjectId;

/**
 * 登录认证服务（docs/04 §3「身份登录」开源行）：本地身份校验、失败限速与登录审计。
 *
 * <p>会话的建立（SecurityContext 写入 HttpSession）属于 Web 层职责，由 {@code AuthController} 完成。
 */
public interface AuthService {

    /**
     * 校验用户名与密码（兼容入口：不带客户端 IP，归入未知 IP 维度）。
     *
     * @param username 登录名
     * @param password 明文密码（调用后不再保留）
     * @return 认证通过的用户
     * @throws TooManyAttemptsException                    该用户名处于失败锁定窗口内（429）
     * @throws io.specferry.core.policy.AuthenticationFailed 凭据无效（401，对外统一「凭据无效」）
     */
    default LoginResult login(String username, String password) {
        return login(username, password, null);
    }

    /**
     * 校验用户名与密码，并按「IP + 用户名」与 IP 全局维度执行限速。
     *
     * @param username 登录名
     * @param password 明文密码（调用后不再保留）
     * @param clientIp 客户端 IP（由 Web 层取 {@code request.getRemoteAddr()}）；为空时归入未知 IP 维度
     * @return 认证通过的用户
     * @throws TooManyAttemptsException                    该用户名或该 IP 处于失败锁定窗口内（429）
     * @throws io.specferry.core.policy.AuthenticationFailed 凭据无效（401，对外统一「凭据无效」）
     */
    LoginResult login(String username, String password, String clientIp);

    /**
     * @param userId             平台用户 ID
     * @param username           登录名
     * @param displayName        展示名
     * @param mustChangePassword 首登强制改密标记；为 true 时会话带标记，仅放行改密相关请求（docs/24 §4.4）
     */
    record LoginResult(ObjectId userId, String username, String displayName, boolean mustChangePassword) {
    }
}
