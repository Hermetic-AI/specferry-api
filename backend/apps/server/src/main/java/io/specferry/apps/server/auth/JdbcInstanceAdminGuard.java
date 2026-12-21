package io.specferry.apps.server.auth;

import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Effect;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;

import java.util.Objects;

/**
 * 平台管理员判定的 JDBC 实现：读 {@code instance_admin} 并要求账号处于启用状态（docs/24 §4.2）。
 * 拒绝时写一条 {@code DENY / PLATFORM_ADMIN_REQUIRED} 审计（归属默认空间，同登录事件），再交由
 * 安全链统一为 403。
 */
public class JdbcInstanceAdminGuard implements InstanceAdminGuard {

    static final String REASON_PLATFORM_ADMIN_REQUIRED = "PLATFORM_ADMIN_REQUIRED";

    private static final String SELECT_IS_ADMIN =
            "SELECT COUNT(*) FROM " + AuthSchema.TABLE_INSTANCE_ADMIN + " ia"
                    + " JOIN " + AuthSchema.TABLE_USER_ACCOUNT + " u ON u.id = ia.user_id"
                    + " WHERE ia.user_id = ? AND u.state = ?";

    private final JdbcTemplate jdbcTemplate;

    private final AuthAuditRecorder auditRecorder;

    public JdbcInstanceAdminGuard(JdbcTemplate jdbcTemplate, AuthAuditRecorder auditRecorder) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.auditRecorder = auditRecorder; // 审计不可用时只跳过记录，不阻断判定
    }

    @Override
    public boolean isAdmin(ObjectId userId) {
        Long count = jdbcTemplate.queryForObject(SELECT_IS_ADMIN, Long.class,
                userId.toBytes(), AuthSchema.STATE_ACTIVE);
        return count != null && count > 0;
    }

    @Override
    public void require(ObjectId userId) {
        if (isAdmin(userId)) {
            return;
        }
        if (auditRecorder != null) {
            auditRecorder.record(null, "admin.access", Effect.DENY, REASON_PLATFORM_ADMIN_REQUIRED,
                    userId, null, null);
        }
        throw new AccessDeniedException("需要平台管理员权限");
    }
}
