package io.specferry.apps.server.api.dto;

import java.util.List;

/**
 * 站点详情视图：站点与其全部发布（docs/03 §4.2）。
 *
 * @param site     站点视图
 * @param releases 该站点的全部发布，创建时间升序
 */
public record DocSiteDetailResponse(DocSiteResponse site, List<DocReleaseResponse> releases) {

    public DocSiteDetailResponse {
        releases = releases == null ? List.of() : List.copyOf(releases);
    }
}
