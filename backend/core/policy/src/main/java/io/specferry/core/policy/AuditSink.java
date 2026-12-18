package io.specferry.core.policy;

/**
 * 审计出口。签名来自 docs/00 §4 的端口表（{@code AuditSink.append}）。
 *
 * <p>成功变更与业务事件在同一事务内写入；拒绝与失败通过独立事务记录。敏感操作在审计不可用时拒绝执行。
 * 公司发行版经 outbox 投递到只追加存储，失败告警重试。
 */
@FunctionalInterface
public interface AuditSink {

    void append(AuditEvent event);
}
