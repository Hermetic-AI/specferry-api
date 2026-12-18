package io.specferry.apps.server.api.dto;

/**
 * 可访问项目视图（工作台联调入口：项目列表）。
 *
 * <p>只返回当前主体持有 {@code contract.read} 且所在空间有效的项目；P0 项目表暂无独立展示名列，
 * {@code displayName} 暂取 slug，后续项目资料字段扩展后再替换。
 *
 * @param projectId   项目 ID
 * @param workspaceId 所属空间 ID
 * @param slug        项目 slug（空间内唯一）
 * @param displayName 展示名（P0 与 slug 相同）
 */
public record ProjectView(String projectId, String workspaceId, String slug, String displayName) {
}
