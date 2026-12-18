package io.specferry.apps.server.auth;

import io.specferry.apps.server.web.TraceIdFilter;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.policy.AuditEvent;
import io.specferry.core.policy.AuditSink;
import io.specferry.core.policy.Effect;
import io.specferry.core.policy.SubjectType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 认证域审计记录器：把登录成功/失败、引导码兑换、RBAC 拒绝等事件写入 {@code audit_event}（docs/04 §3）。
 *
 * <p>归属规则：登录属实例级事件，未显式给空间时归入默认空间（slug 取
 * {@link AuthSchema#DEFAULT_WORKSPACE_SLUG}，由引导码兑换创建，docs/04 §1）。未知用户名的登录失败
 * 以「用户名 SHA-256 派生的确定性占位主体」落审计（不暴露原用户名，避免枚举输入进入审计表），
 * 已知主体仍使用真实 userId。默认空间不存在（实例尚未初始化）时无法满足 {@link AuditEvent} 对
 * workspace 的非空约束，跳过并记录 WARN。审计写入失败不阻断主流程（{@code JdbcAuditSink} 内部兜底）。
 */
public class JdbcAuthAuditRecorder implements AuthAuditRecorder {

    private static final Logger log = LoggerFactory.getLogger(JdbcAuthAuditRecorder.class);

    private final JdbcTemplate jdbcTemplate;

    private final ObjectProvider<AuditSink> auditSinkProvider;

    public JdbcAuthAuditRecorder(JdbcTemplate jdbcTemplate, ObjectProvider<AuditSink> auditSinkProvider) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.auditSinkProvider = Objects.requireNonNull(auditSinkProvider, "auditSinkProvider must not be null");
    }

    @Override
    public void record(ObjectId workspaceId, String action, Effect decision, String reasonCode,
            ObjectId actorId, String resourceType, ObjectId resourceId) {
        recordForSubject(workspaceId, action, decision, reasonCode, actorId, null, resourceType, resourceId);
    }

    @Override
    public void recordForSubject(ObjectId workspaceId, String action, Effect decision, String reasonCode,
            ObjectId actorId, String subject, String resourceType, ObjectId resourceId) {
        ObjectId effectiveWorkspace = workspaceId != null ? workspaceId : defaultWorkspaceId();
        if (effectiveWorkspace == null) {
            log.warn("审计事件缺少归属空间（默认空间不存在），跳过记录 action={}", action);
            return;
        }
        ObjectId effectiveActor = actorId != null ? actorId : placeholderActorId(subject);
        if (effectiveActor == null) {
            log.warn("审计事件缺少主体归属，跳过记录 action={}", action);
            return;
        }
        AuditEvent event = new AuditEvent(UUID.randomUUID(), effectiveWorkspace, null,
                SubjectType.USER, effectiveActor, action, resourceType, resourceId,
                decision, reasonCode, MDC.get(TraceIdFilter.MDC_KEY),
                null, null, Instant.now());
        auditSinkProvider.ifAvailable(sink -> sink.append(event));
    }

    /**
     * 未知用户名派生确定性占位主体：对用户名取 SHA-256，截取前 16 字节并按 UUID v4 规范设置
     * version/variant 位，得到合法 {@link ObjectId}；同一用户名始终得到同一 ID，且不暴露原用户名。
     *
     * @param subject 登录名；为空时返回 null（无主体可归属）
     */
    static ObjectId placeholderActorId(String subject) {
        if (subject == null || subject.isEmpty()) {
            return null;
        }
        byte[] digest = Sha256Digest.of(subject.getBytes(StandardCharsets.UTF_8)).bytes();
        byte[] bytes = Arrays.copyOf(digest, 16);
        bytes[6] = (byte) ((bytes[6] & 0x0f) | 0x40);
        bytes[8] = (byte) ((bytes[8] & 0x3f) | 0x80);
        return ObjectId.fromBytes(bytes);
    }

    /** 默认空间（docs/04 §1：引导码兑换创建 slug 为 default 的空间）。 */
    private ObjectId defaultWorkspaceId() {
        List<byte[]> rows = jdbcTemplate.query(AuthSchema.SQL_SELECT_DEFAULT_WORKSPACE,
                (rs, rowNum) -> rs.getBytes("id"),
                AuthSchema.DEFAULT_WORKSPACE_SLUG, AuthSchema.STATE_ACTIVE);
        return rows.isEmpty() ? null : ObjectId.fromBytes(rows.get(0));
    }
}
