package io.specferry.adapters.mysql;

import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Action;
import io.specferry.core.policy.Decision;
import io.specferry.core.policy.PolicyContext;
import io.specferry.core.policy.PolicyProvider;
import io.specferry.core.policy.PrincipalRef;
import io.specferry.core.policy.ResourceRef;
import io.specferry.core.policy.SubjectType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

/**
 * {@link PolicyProvider} 的 JDBC 实现（docs/04 §2.2 授权算法的 P0 子集）。
 *
 * <p>判定流程：资源引用携带的 {@code workspaceId/projectId} 为准 → project 资源从 {@code project}
 * 表反查空间归属（不存在的项目或空间不匹配即拒绝）→ 主体须为该空间的有效成员 → 汇总其 workspace
 * 与 project 两种作用域的 {@code role_binding}（P0 主体只有 user，无组与服务账号绑定）→ 联
 * {@code role_action} 包含动作权限码 → 命中 {@code ALLOW(ROLE_GRANTED)}，否则 {@code DENY(DEFAULT_DENY)}。
 * 策略提供方查询异常时同样拒绝（core/policy 的硬约束：任何适用的 DENY 优先，其余拒绝）。
 *
 * <p>P0 不做授权缓存：{@code role_action} 命中与否经索引点查，代价可接受；缓存键与失效策略随
 * policy_epoch 一并在 P1 引入（docs/04 §2.2 第 3、5 条）。不做组件扫描注册，由
 * {@link SpecFerryMysqlAutoConfiguration} 装配。
 */
public class JdbcPolicyProvider implements PolicyProvider {

    private static final Logger log = LoggerFactory.getLogger(JdbcPolicyProvider.class);

    /** project 行的空间归属，用于回查与一致性核对（docs/04 §2.2 第 1 条）。 */
    private static final String SELECT_PROJECT_WORKSPACE =
            "SELECT workspace_id FROM project WHERE id = ?";

    /** 空间有效成员（成员存在不自动拥有项目权限，但不是成员一律拒绝，docs/04 §2）。 */
    private static final String SELECT_ACTIVE_MEMBERSHIP =
            "SELECT COUNT(*) FROM workspace_member WHERE workspace_id = ? AND user_id = ? AND state = 'ACTIVE'";

    /**
     * 汇总主体在该空间 workspace 与 project 两种作用域、且未过期的角色绑定所授予的动作。
     * role 一并限定在同一空间，防止跨空间角色引用（docs/04 §2：业务查询显式带 workspace_id）。
     */
    private static final String COUNT_GRANTED_BINDINGS =
            "SELECT COUNT(*) FROM role_binding rb"
                    + " JOIN role r ON r.id = rb.role_id AND r.workspace_id = rb.workspace_id"
                    + " JOIN role_action ra ON ra.role_id = rb.role_id"
                    + " WHERE rb.workspace_id = ? AND rb.subject_type = 'user' AND rb.subject_id = ?"
                    + " AND ra.action = ?"
                    + " AND ((rb.scope_type = 'workspace' AND rb.scope_id = ?)"
                    + " OR (rb.scope_type = 'project' AND rb.scope_id = ?))"
                    + " AND (rb.expires_at IS NULL OR rb.expires_at > ?)";

    private final JdbcTemplate jdbcTemplate;

    public JdbcPolicyProvider(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public Decision decide(PrincipalRef actor, Action action, ResourceRef resource, PolicyContext context) {
        try {
            // P0 主体只有用户；组与服务账号绑定随 P1 启用（docs/04 §2）
            if (actor.type() != SubjectType.USER) {
                return Decision.deny(Decision.DEFAULT_DENY);
            }
            ObjectId workspaceId = resource.workspaceId();
            if (resource.projectId() != null && !projectBelongsToWorkspace(resource.projectId(), workspaceId)) {
                // 不存在的项目 → DENY（docs/04 §2.2：服务端从资源 ID 回查项目与空间，核对归属）
                return Decision.deny(Decision.DEFAULT_DENY);
            }
            if (!isActiveMember(workspaceId, actor.id())) {
                return Decision.deny(Decision.DEFAULT_DENY);
            }
            return hasGrantedBinding(workspaceId, resource.projectId(), actor.id(), action) ? Decision.allow("ROLE_GRANTED") : Decision.deny(Decision.DEFAULT_DENY);
        } catch (DataAccessException e) {
            // 策略提供方异常时同样拒绝（core/policy package-info 的硬约束）
            log.error("授权判定查询失败，按 DEFAULT_DENY 拒绝 action={}", action.code(), e);
            return Decision.deny(Decision.DEFAULT_DENY);
        }
    }

    /** project 资源从 project 表反查 workspace；不存在的项目或与引用携带的空间不一致即拒绝。 */
    private boolean projectBelongsToWorkspace(ObjectId projectId, ObjectId workspaceId) {
        List<byte[]> owners = jdbcTemplate.query(SELECT_PROJECT_WORKSPACE,
                (rs, rowNum) -> rs.getBytes("workspace_id"), projectId.toBytes());
        return !owners.isEmpty() && ObjectId.fromBytes(owners.get(0)).equals(workspaceId);
    }

    private boolean isActiveMember(ObjectId workspaceId, ObjectId userId) {
        Long count = jdbcTemplate.queryForObject(SELECT_ACTIVE_MEMBERSHIP, Long.class,
                workspaceId.toBytes(), userId.toBytes());
        return count != null && count > 0;
    }

    private boolean hasGrantedBinding(ObjectId workspaceId, ObjectId projectId, ObjectId userId, Action action) {
        Long count = jdbcTemplate.queryForObject(COUNT_GRANTED_BINDINGS, Long.class,
                workspaceId.toBytes(), userId.toBytes(), action.code(),
                workspaceId.toBytes(), projectId == null ? null : projectId.toBytes(), LocalDateTime.now(ZoneOffset.UTC));
        return count != null && count > 0;
    }
}
