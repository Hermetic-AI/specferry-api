package io.specferry.apps.server.service.impl;

import io.specferry.apps.server.web.TraceIdFilter;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.AuditEvent;
import io.specferry.core.policy.AuditSink;
import io.specferry.core.policy.Effect;
import io.specferry.core.policy.SubjectType;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Instant;
import java.util.UUID;

/**
 * 项目/成员管理写操作的审计辅助：统一构造 {@link AuditEvent} 并交 {@link AuditSink} 落库。
 *
 * <p>审计只在业务事务成功提交之后调用（先变更后审计），并显式带上 projectId 与资源信息，
 * 便于审计查询按项目过滤；AuditSink 不可用（无 DB 测试上下文）时静默跳过。
 */
final class ManagementAudit {

    static final String ACTION_PROJECT_CREATE = "project.create";
    static final String ACTION_PROJECT_UPDATE = "project.update";
    static final String ACTION_PROJECT_ARCHIVE = "project.archive";
    static final String ACTION_PROJECT_DELETE = "project.delete";
    static final String ACTION_PROJECT_RESTORE = "project.restore";
    static final String ACTION_LINE_CREATE = "line.create";
    static final String ACTION_LINE_RENAME = "line.rename";
    static final String ACTION_LINE_ARCHIVE = "line.archive";
    static final String ACTION_MEMBER_GRANT = "member.grant";
    static final String ACTION_MEMBER_ROLE_CHANGE = "member.role_change";
    static final String ACTION_MEMBER_REMOVE = "member.remove";

    static final String RESOURCE_PROJECT = "project";
    static final String RESOURCE_LINE = "line";
    static final String RESOURCE_MEMBER = "member";

    private ManagementAudit() {
    }

    /**
     * 记录一条成功的写操作审计。
     *
     * @param sinkProvider 审计出口提供器（可缺席）
     * @param workspaceId  归属空间
     * @param projectId    归属项目
     * @param actorId      操作主体
     * @param action       动作编码
     * @param resourceType 资源类型
     * @param resourceId   资源 ID
     * @param reasonCode   原因码
     */
    static void record(ObjectProvider<AuditSink> sinkProvider, ObjectId workspaceId, ObjectId projectId,
            ObjectId actorId, String action, String resourceType, ObjectId resourceId, String reasonCode) {
        AuditSink sink = sinkProvider.getIfAvailable();
        if (sink == null) {
            return;
        }
        sink.append(new AuditEvent(UUID.randomUUID(), workspaceId, projectId, SubjectType.USER, actorId,
                action, resourceType, resourceId, Effect.ALLOW, reasonCode,
                MDC.get(TraceIdFilter.MDC_KEY), null, null, Instant.now()));
    }
}
