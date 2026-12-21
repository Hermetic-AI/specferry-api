package io.specferry.apps.server.auth;

import io.specferry.core.model.ObjectId;

import java.util.Optional;

/**
 * 用户目录：按登录名查询本地账号（docs/04 §3）。
 *
 * <p>登录、审计归属与提交主体解析共用；实现由 {@code AuthAutoConfiguration} 在装配了
 * {@code JdbcTemplate} 时提供。P0 只接入本地身份（issuer 为 {@code specferry:local}）。
 */
public interface UserDirectory {

    /**
     * 按登录名查询用户，不区分账号状态（供审计归属等场景使用）。
     *
     * @param username 登录名，即 {@code identity.subject}
     */
    Optional<UserRecord> byUsername(String username);

    /**
     * 按登录名查询有效用户，供写操作解析提交主体。
     *
     * @throws io.specferry.core.policy.AuthenticationFailed 账号不存在或已停用时抛出（401 语义，
     *         对外统一呈现「凭据无效」）
     */
    UserRecord requireByUsername(String username);

    /**
     * @param userId             平台用户 ID
     * @param displayName        展示名
     * @param mustChangePassword 首登强制改密标记（docs/24 §4.1，V14）
     */
    record UserRecord(ObjectId userId, String displayName, boolean mustChangePassword) {
    }
}
