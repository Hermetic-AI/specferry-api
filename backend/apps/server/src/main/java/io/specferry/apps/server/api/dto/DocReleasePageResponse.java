package io.specferry.apps.server.api.dto;

import java.util.List;

/**
 * 站点发布历史分页视图（P1-07）：{@code GET /api/v1/sites/{siteId}/releases?page&size} 的响应。
 *
 * @param items 当前页发布，创建时间升序
 * @param total 该站点发布总数
 * @param page  当前页（从 0 起）
 * @param size  实际页大小（超过服务端上限时已收敛到上限）
 */
public record DocReleasePageResponse(List<DocReleaseResponse> items, long total, int page, int size) {

    public DocReleasePageResponse {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
