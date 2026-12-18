package io.specferry.adapters.mysql;

import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.AuditEvent;
import io.specferry.core.policy.AuditSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;

/**
 * {@link AuditSink} 的 JDBC 实现：{@code audit_event} 只追加写入（docs/04 §2–§3）。
 *
 * <p>每次 {@link #append} 以 {@code REQUIRES_NEW} 独立事务落库：拒绝与失败事件的记录不随主流程回滚。
 * 审计写入失败不阻断主流程，仅记录 ERROR 日志（P0 简化；docs/04 §3 的「敏感操作审计不可用时拒绝执行」
 * 由调用方按操作类型自行升级）。{@link AuditEvent} 中的 {@code beforeHash/afterHash} 属变更摘要，
 * P0 审计表不含该两列，暂不落库。
 */
public class JdbcAuditSink implements AuditSink {

    private static final Logger log = LoggerFactory.getLogger(JdbcAuditSink.class);

    private static final String INSERT_AUDIT =
            "INSERT INTO audit_event(event_id, workspace_id, project_id, actor_type, actor_id,"
                    + " action, resource_type, resource_id, decision, reason_code, trace_id, created_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private final JdbcTemplate jdbcTemplate;

    private final TransactionTemplate independentTransactions;

    public JdbcAuditSink(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        Objects.requireNonNull(transactionManager, "transactionManager must not be null");
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        // 拒绝与失败经独立事务记录（docs/04 §3），不随调用方事务回滚
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.independentTransactions = template;
    }

    @Override
    public void append(AuditEvent event) {
        try {
            independentTransactions.executeWithoutResult(status -> jdbcTemplate.update(INSERT_AUDIT,
                    uuidBytes(event.eventId()),
                    event.workspaceId().toBytes(),
                    event.projectId() == null ? null : event.projectId().toBytes(),
                    event.actorType().code(),
                    event.actorId().toBytes(),
                    event.action(),
                    event.resourceType(),
                    event.resourceId() == null ? null : event.resourceId().toBytes(),
                    event.decision().name(),
                    event.reasonCode(),
                    event.traceId(),
                    LocalDateTime.ofInstant(event.createdAt(), ZoneOffset.UTC)));
        } catch (RuntimeException e) {
            log.error("审计写入失败，不阻断主流程 eventId={} action={}", event.eventId(), event.action(), e);
        }
    }

    /** UUID 统一按 BINARY(16) 大端存储，与 {@link ObjectId#fromBytes(byte[])} 的还原约定一致。 */
    private static byte[] uuidBytes(java.util.UUID uuid) {
        return java.nio.ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }
}
