package io.specferry.apps.server.api.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 生成同步计划请求体（docs/01 §5「预览」）。
 *
 * @param projectId 项目 ID（规范形式的 UUID v4）
 * @param lineId    协作线 ID（规范形式的 UUID v4）
 */
public record SyncPlanRequestDto(
        @NotBlank(message = "projectId 不能为空")
        String projectId,
        String bindingId,
        @NotBlank(message = "lineId 不能为空")
        String lineId) {
}
