package io.specferry.apps.server.api.dto;

import java.util.List;

/**
 * 审计查询分页响应（P1-04）。
 *
 * @param items 当前页事件（created_at 倒序）
 * @param total 满足条件的总条数
 * @param page  当前页码（从 0 起）
 * @param size  每页大小
 */
public record AuditPageResponse(List<AuditEventView> items, long total, int page, int size) {

    public AuditPageResponse {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
