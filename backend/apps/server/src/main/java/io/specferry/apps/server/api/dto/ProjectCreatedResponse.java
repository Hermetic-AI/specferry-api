package io.specferry.apps.server.api.dto;

/**
 * 创建项目响应（P1-03）：项目资料 + 原子创建的默认协作线 main 的初始水位信息。
 *
 * @param projectId       项目 ID
 * @param workspaceId     所属空间 ID
 * @param slug            项目 slug
 * @param displayName     展示名
 * @param state           项目状态（新建为 ACTIVE）
 * @param defaultLineId   默认协作线 ID
 * @param defaultLineName 默认协作线名称（main）
 * @param rev             默认协作线当前水位（新建为 0）
 * @param rootHash        默认协作线根摘要（空线根 {@code sha256("[]")}）
 */
public record ProjectCreatedResponse(
        String projectId,
        String workspaceId,
        String slug,
        String displayName,
        String state,
        String defaultLineId,
        String defaultLineName,
        long rev,
        String rootHash) {
}
