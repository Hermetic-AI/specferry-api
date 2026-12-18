package io.specferry.apps.server.service;

import io.specferry.apps.server.api.dto.AuditPageResponse;

import java.time.Instant;

/**
 * 审计查询服务（P1-04）：按项目/空间、主体、动作、资源、追踪号与时间区间分页检索 audit_event。
 */
public interface AuditQueryService {

    /**
     * 分页查询审计事件。
     *
     * <p>授权口径：指定 projectId 时要求对该项目具备 {@code audit.read}；未指定时要求主体是空间
     * ACTIVE 成员且持有 workspace 作用域的 {@code audit.read}。
     *
     * @param filter        查询条件与分页参数
     * @param principalName 已认证主体名
     * @return 分页结果（created_at 倒序）
     */
    AuditPageResponse query(AuditFilter filter, String principalName);

    /**
     * 审计查询条件。
     *
     * @param projectId    项目 ID（可空）
     * @param workspaceId  空间 ID（可空；未指定 projectId 时为空则取主体默认空间）
     * @param actorId      主体用户 ID（可空）
     * @param action       动作编码（可空）
     * @param resourceType 资源类型（可空）
     * @param resourceId   资源 ID（可空）
     * @param traceId      追踪 ID（可空）
     * @param from         起始时间（含，UTC，可空）
     * @param to           结束时间（含，UTC，可空）
     * @param page         页码（从 0 起）
     * @param size         每页大小（1..100）
     */
    record AuditFilter(
            String projectId,
            String workspaceId,
            String actorId,
            String action,
            String resourceType,
            String resourceId,
            String traceId,
            Instant from,
            Instant to,
            int page,
            int size) {
    }
}
