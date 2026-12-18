package io.specferry.apps.server.api.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 创建文档站点请求体（docs/03 §4.2）。
 *
 * @param slug     站点标识，项目内唯一
 * @param audience 受众，P0 只接受 {@code MEMBERS}
 */
public record DocCreateSiteRequestDto(
        @NotBlank(message = "slug 不能为空")
        String slug,
        @NotBlank(message = "audience 不能为空")
        String audience) {
}
