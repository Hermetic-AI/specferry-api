package io.specferry.apps.server.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 创建项目请求体（P1-03）。
 *
 * <p>{@code workspaceId} 可空：为空时取当前用户第一个 ACTIVE 成员空间（优先 default 空间）；
 * 传入时必须校验当前用户是该空间的 ACTIVE 成员。
 *
 * @param workspaceId 所属空间 ID（可空）
 * @param slug        项目 slug（空间内唯一）
 * @param displayName 展示名（可空，缺省取 slug）
 */
public record ProjectCreateRequestDto(
        String workspaceId,
        @NotBlank(message = "slug 不能为空")
        @Size(max = 160, message = "slug 长度不能超过 160")
        String slug,
        @Size(max = 255, message = "displayName 长度不能超过 255")
        String displayName) {
}
