package io.specferry.apps.server.api.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 建立同步绑定请求体（docs/01 §5「首次绑定」）。
 *
 * @param projectId 项目 ID（规范形式的 UUID v4）
 * @param lineId    协作线 ID（规范形式的 UUID v4）
 * @param ref       Git 引用（如 {@code refs/heads/main}）
 * @param subdir    仓库内子目录，可空（空串表示整个仓库）
 */
public record SyncBindingRequestDto(
        @NotBlank(message = "projectId 不能为空")
        String projectId,
        @NotBlank(message = "lineId 不能为空")
        String lineId,
        @NotBlank(message = "ref 不能为空")
        String ref,
        String subdir) {
}
