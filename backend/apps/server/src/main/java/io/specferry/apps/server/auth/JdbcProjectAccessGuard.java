package io.specferry.apps.server.auth;

import io.specferry.apps.server.web.TraceIdFilter;
import io.specferry.apps.server.service.LineArchivedException;
import io.specferry.apps.server.service.ProjectArchivedException;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Action;
import io.specferry.core.policy.AuditEvent;
import io.specferry.core.policy.AuditSink;
import io.specferry.core.policy.Decision;
import io.specferry.core.policy.Effect;
import io.specferry.core.policy.PolicyContext;
import io.specferry.core.policy.PolicyProvider;
import io.specferry.core.policy.PrincipalRef;
import io.specferry.core.policy.ResourceRef;
import io.specferry.core.policy.SubjectType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link ProjectAccessGuard} 的 JDBC 实现（docs/04 §2.2 第 1、2 条）。
 *
 * <p>从资源 ID 回查项目与空间（{@code project.workspace_id}），构造 {@link ResourceRef} 后交
 * {@link PolicyProvider} 判定目标动作（写路径 {@code contract.write}、读路径
 * {@code contract.read}、Git 同步 {@code project.sync} 等）；拒绝时以项目实际归属空间写入审计
 * 再抛 {@link AccessDeniedException}。项目未登记（鉴权域无该行）时同样拒绝：拒绝审计归入默认
 * 空间（slug=default）并记原因码 {@code PROJECT_NOT_FOUND}；默认空间也不存在时仅记 WARN 日志。
 */
public class JdbcProjectAccessGuard implements ProjectAccessGuard {

    private static final Logger log = LoggerFactory.getLogger(JdbcProjectAccessGuard.class);

    /** 资源类型：项目（docs/04 §2 资源类型受控清单）。 */
    private static final String RESOURCE_TYPE_PROJECT = "project";

    /** 拒绝原因码：项目未登记/不存在。 */
    static final String REASON_PROJECT_NOT_FOUND = "PROJECT_NOT_FOUND";

    /** P0 不含 policy_epoch 列，授权上下文传 0；缓存随 P1 引入时一并接入（docs/04 §2.2 第 3 条）。 */
    private static final long POLICY_EPOCH_P0 = 0L;

    private static final String SELECT_PROJECT_WORKSPACE =
            "SELECT workspace_id FROM " + AuthSchema.TABLE_PROJECT + " WHERE id = ? AND state <> 'DELETED'";

    private final JdbcTemplate jdbcTemplate;

    private final ObjectProvider<PolicyProvider> policyProviderProvider;

    private final ObjectProvider<AuditSink> auditSinkProvider;

    public JdbcProjectAccessGuard(JdbcTemplate jdbcTemplate,
            ObjectProvider<PolicyProvider> policyProviderProvider, ObjectProvider<AuditSink> auditSinkProvider) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.policyProviderProvider = Objects.requireNonNull(policyProviderProvider,
                "policyProviderProvider must not be null");
        this.auditSinkProvider = Objects.requireNonNull(auditSinkProvider, "auditSinkProvider must not be null");
    }

    @Override
    public void checkContractWrite(ObjectId projectId, ObjectId actorId) {
        authorize(projectId, actorId, Action.CONTRACT_WRITE);
    }

    @Override
    public void checkContractRead(ObjectId projectId, ObjectId actorId) {
        authorize(projectId, actorId, Action.CONTRACT_READ);
    }

    @Override
    public void checkLineRead(ObjectId projectId, ObjectId lineId, ObjectId actorId) {
        checkContractRead(projectId, actorId);
        jdbcTemplate.query("""
                SELECT p.state, p.archived_at, l.archived_at
                FROM project p JOIN project_line l ON p.id = l.project_id
                WHERE p.id = ? AND l.line_id = ?
                """, rs -> {
            if ("ARCHIVED".equals(rs.getString(1)) || rs.getObject(2) != null) {
                throw new ProjectArchivedException("项目已归档");
            }
            if (rs.getObject(3) != null) throw new LineArchivedException("协作线已归档");
        }, projectId.toBytes(), lineId.toBytes());
    }

    /** 授权主体对项目执行目标动作：回查空间归属 → 策略判定 → 拒绝审计后抛 403。 */
    @Override
    public void authorize(ObjectId projectId, ObjectId actorId, Action action) {
        List<byte[]> owners = jdbcTemplate.query(SELECT_PROJECT_WORKSPACE,
                (rs, rowNum) -> rs.getBytes("workspace_id"), projectId.toBytes());
        if (owners.isEmpty()) {
            // docs/04 §2.2：无权知道存在性的资源统一不暴露；P0 以 403 拒绝（404 细化随资源目录工单）
            log.warn("项目未登记，拒绝 {} 操作 projectId={}", action.code(), projectId.value());
            auditProjectNotFound(projectId, actorId, action);
            throw new AccessDeniedException("项目不存在或未登记");
        }
        ObjectId workspaceId = ObjectId.fromBytes(owners.get(0));
        ResourceRef resource = new ResourceRef(RESOURCE_TYPE_PROJECT, projectId, projectId, workspaceId,
                null, null);
        PolicyProvider policyProvider = policyProviderProvider.getObject();
        Decision decision = policyProvider.decide(PrincipalRef.user(actorId), action,
                resource, PolicyContext.empty(POLICY_EPOCH_P0));
        if (!decision.isAllowed()) {
            auditDenial(workspaceId, projectId, actorId, action, decision);
            throw new AccessDeniedException("没有执行该操作的权限");
        }
    }

    /**
     * 未登记项目的拒绝审计：项目不存在时没有空间归属，归入默认空间（slug=default）并记原因码
     * {@code PROJECT_NOT_FOUND}；默认空间也不存在（实例未初始化）时仅记录 WARN 日志。
     */
    private void auditProjectNotFound(ObjectId projectId, ObjectId actorId, Action action) {
        List<byte[]> workspaces = jdbcTemplate.query(AuthSchema.SQL_SELECT_DEFAULT_WORKSPACE,
                (rs, rowNum) -> rs.getBytes("id"),
                AuthSchema.DEFAULT_WORKSPACE_SLUG, AuthSchema.STATE_ACTIVE);
        if (workspaces.isEmpty()) {
            log.warn("默认空间不存在，跳过项目未登记的拒绝审计 projectId={} action={}",
                    projectId.value(), action.code());
            return;
        }
        ObjectId workspaceId = ObjectId.fromBytes(workspaces.get(0));
        auditSinkProvider.ifAvailable(sink -> sink.append(new AuditEvent(
                UUID.randomUUID(), workspaceId, projectId, SubjectType.USER, actorId,
                action.code(), RESOURCE_TYPE_PROJECT, projectId,
                Effect.DENY, REASON_PROJECT_NOT_FOUND, MDC.get(TraceIdFilter.MDC_KEY), null, null,
                Instant.now())));
    }

    /** RBAC 拒绝审计：action 记为被拒动作，决策与原因码随事件落库（docs/04 §3）。 */
    private void auditDenial(ObjectId workspaceId, ObjectId projectId, ObjectId actorId, Action action,
            Decision decision) {
        auditSinkProvider.ifAvailable(sink -> sink.append(new AuditEvent(
                UUID.randomUUID(), workspaceId, projectId, SubjectType.USER, actorId,
                action.code(), RESOURCE_TYPE_PROJECT, projectId,
                decision.effect(), decision.reasonCode(), MDC.get(TraceIdFilter.MDC_KEY), null, null,
                Instant.now())));
    }
}
