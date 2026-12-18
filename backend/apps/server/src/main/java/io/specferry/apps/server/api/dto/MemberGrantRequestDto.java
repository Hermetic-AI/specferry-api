package io.specferry.apps.server.api.dto;

import jakarta.validation.constraints.NotBlank;

import java.time.Instant;

/**
 * 授予/添加项目成员请求体（P1-04）。
 *
 * @param username  目标用户登录名（identity.subject）
 * @param roleCode  空间内角色编码（如 admin / developer 或自定义角色）
 * @param expiresAt 绑定过期时间（UTC），可空表示不过期
 */
public record MemberGrantRequestDto(
        @NotBlank(message = "username 不能为空")
        String username,
        @NotBlank(message = "roleCode 不能为空")
        String roleCode,
        Instant expiresAt) {
}
