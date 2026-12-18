package io.specferry.apps.server.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 协作线创建/改名请求体（P1-03）。
 *
 * @param name 协作线名称（同项目内唯一，长度不超过 160）
 */
public record LineNameRequestDto(
        @NotBlank(message = "name 不能为空")
        @Size(max = 160, message = "name 长度不能超过 160")
        String name) {
}
