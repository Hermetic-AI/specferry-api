package io.specferry.apps.server.auth;

import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Effect;

/**
 * 认证域审计记录（docs/04 §3）：登录成功/失败、引导码兑换、RBAC 拒绝统一经此落
 * {@code audit_event}，由 MySQL 适配器的 {@code AuditSink} 以独立事务追加写入。
 */
public interface AuthAuditRecorder {

    /**
     * 记录一条主体为当前用户的审计事件。
     *
     * @param workspaceId  归属空间；登录等实例级事件传 null，由实现归入默认空间
     * @param action       动作编码（权限动作用 {@code Action.code()}）
     * @param decision     结论
     * @param reasonCode   原因码
     * @param actorId      主体 ID；主体未知传 null（事件被跳过）
     * @param resourceType 资源类型，无则 null
     * @param resourceId   资源 ID，无则 null
     */
    void record(ObjectId workspaceId, String action, Effect decision, String reasonCode,
            ObjectId actorId, String resourceType, ObjectId resourceId);

    /**
     * 记录审计事件；主体未知时可附带登录名，由实现派生不暴露原值的确定性占位主体。
     *
     * <p>默认实现向后兼容：忽略 {@code subject}，等价于 {@link #record}。
     *
     * @param workspaceId  归属空间；登录等实例级事件传 null，由实现归入默认空间
     * @param action       动作编码（权限动作用 {@code Action.code()}）
     * @param decision     结论
     * @param reasonCode   原因码
     * @param actorId      已知主体 ID；未知传 null
     * @param subject      主体登录名，仅在 {@code actorId} 为 null 时用于派生占位主体，不落库
     * @param resourceType 资源类型，无则 null
     * @param resourceId   资源 ID，无则 null
     */
    default void recordForSubject(ObjectId workspaceId, String action, Effect decision, String reasonCode,
            ObjectId actorId, String subject, String resourceType, ObjectId resourceId) {
        record(workspaceId, action, decision, reasonCode, actorId, resourceType, resourceId);
    }
}
