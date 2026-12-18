package io.specferry.apps.server.api.dto;

import java.time.Instant;

/**
 * 项目归档响应（P1-03）：归档时间与归档前统计的关联资源数量。
 *
 * @param projectId        项目 ID
 * @param state            项目状态（ARCHIVED）
 * @param archivedAt       归档时间（UTC）；幂等重复归档时返回原归档时间
 * @param syncBindingCount 关联的同步绑定数量
 * @param releaseCount     关联的发布任务（doc_release）数量
 */
public record ProjectArchiveResponse(
        String projectId,
        String state,
        Instant archivedAt,
        long syncBindingCount,
        long releaseCount) {
}
