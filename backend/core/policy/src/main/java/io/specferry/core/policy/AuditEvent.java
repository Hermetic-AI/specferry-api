package io.specferry.core.policy;

import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 审计事件，与 {@code audit_event} 表列一一对应（docs/04 §2）。
 *
 * <p>只存摘要、资源 ID、结果和必要元数据；Cookie、Authorization、票据、原始 URL 查询串及请求响应正文不得进入审计。
 *
 * @param eventId      事件 ID
 * @param workspaceId  空间
 * @param projectId    项目，空间级事件为 null
 * @param actorType    主体类型
 * @param actorId      主体 ID
 * @param action       动作编码，权限动作用 {@link Action#code()}
 * @param resourceType 资源类型
 * @param resourceId   资源 ID
 * @param decision     结论
 * @param reasonCode   原因码
 * @param traceId      追踪 ID，用于关联同一请求内的多条审计
 * @param beforeHash   变更前摘要，无则 null
 * @param afterHash    变更后摘要，无则 null
 * @param createdAt    发生时间（UTC）
 */
public record AuditEvent(
        UUID eventId,
        ObjectId workspaceId,
        ObjectId projectId,
        SubjectType actorType,
        ObjectId actorId,
        String action,
        String resourceType,
        ObjectId resourceId,
        Effect decision,
        String reasonCode,
        String traceId,
        Sha256Digest beforeHash,
        Sha256Digest afterHash,
        Instant createdAt) {

    public AuditEvent {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(workspaceId, "workspaceId must not be null");
        Objects.requireNonNull(actorType, "actorType must not be null");
        Objects.requireNonNull(actorId, "actorId must not be null");
        Objects.requireNonNull(action, "action must not be null");
        Objects.requireNonNull(decision, "decision must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }
}
