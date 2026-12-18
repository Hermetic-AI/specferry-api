package io.specferry.apps.server.api.dto;

/**
 * 文档站点视图（docs/03 §4.2）。
 *
 * @param siteId           站点 ID
 * @param projectId        所属项目 ID
 * @param slug             站点标识，项目内唯一
 * @param audience         受众（P0 固定 MEMBERS）
 * @param currentReleaseId 当前生效的发布 ID，从未成功发布过为 null
 * @param lockVersion      乐观并发版本号（建发布/回滚的 CAS 基准）
 */
public record DocSiteResponse(
        String siteId,
        String projectId,
        String slug,
        String audience,
        String currentReleaseId,
        long lockVersion) {
}
