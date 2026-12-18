package io.specferry.apps.server.api.dto;

import jakarta.validation.constraints.Size;

/**
 * 修改项目资料请求体（P1-03）：displayName 与 slug 至少提供一个，均提供时一起更新。
 *
 * @param displayName 新展示名（可空表示不改）
 * @param slug        新 slug（可空表示不改；空间内唯一，冲突 409 PROJECT_CONFLICT）
 */
public record ProjectUpdateRequestDto(
        @Size(max = 255, message = "displayName 长度不能超过 255")
        String displayName,
        @Size(max = 160, message = "slug 长度不能超过 160")
        String slug) {
}
