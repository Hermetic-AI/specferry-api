package io.specferry.apps.server.api.dto;

import jakarta.validation.constraints.NotBlank;

import java.time.Instant;

/**
 * 调整项目成员角色请求体（P1-04）。
 *
 * @param roleCode  新的空间内角色编码
 * @param expiresAt 绑定过期时间（UTC），可空表示不过期
 */
public record MemberUpdateRequestDto(
        @NotBlank(message = "roleCode 不能为空")
        String roleCode,
        Instant expiresAt) {
}
