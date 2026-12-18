package io.specferry.apps.server.api.dto;

import java.time.Instant;

/**
 * outbox 运维查询/重放视图（P1-02/09-B06）。
 *
 * @param eventId     事件 ID
 * @param projectId   所属项目
 * @param lineId      所属协作线
 * @param rev         事件对应版本
 * @param type        事件类型
 * @param state       PENDING / LEASED / DISPATCHED / OBSERVED / FAILED
 * @param attempt     真实投递尝试次数
 * @param waitAttempt 等待消费者次数（缺失 handler 不消耗 attempt）
 * @param nextTry     下次可投递时间
 * @param leaseUntil  当前租约截止时间
 * @param handlerName 最近处理的消费者名称
 * @param lastError   最近失败摘要
 */
public record OutboxEventView(
        String eventId,
        String projectId,
        String lineId,
        long rev,
        String type,
        String state,
        int attempt,
        int waitAttempt,
        Instant nextTry,
        Instant leaseUntil,
        String handlerName,
        String lastError) {
}
