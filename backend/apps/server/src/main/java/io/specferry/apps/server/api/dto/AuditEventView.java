package io.specferry.apps.server.api.dto;

import java.time.Instant;

/**
 * 审计事件视图（P1-04）：只暴露 audit_event 表已有摘要字段，不含凭据与请求正文。
 *
 * @param eventId      事件 ID
 * @param workspaceId  归属空间 ID
 * @param projectId    项目 ID（空间级事件为 null）
 * @param actorId      主体用户 ID
 * @param action       动作编码
 * @param resourceType 资源类型（可空）
 * @param resourceId   资源 ID（可空）
 * @param decision     结论（ALLOW/DENY）
 * @param reasonCode   原因码
 * @param traceId      追踪 ID（可空）
 * @param createdAt    发生时间（UTC）
 */
public record AuditEventView(
        String eventId,
        String workspaceId,
        String projectId,
        String actorId,
        String action,
        String resourceType,
        String resourceId,
        String decision,
        String reasonCode,
        String traceId,
        Instant createdAt) {
}
