package io.specferry.apps.server.auth;

import jakarta.validation.constraints.NotBlank;

/**
 * 登录请求体（docs/04 §3）。
 *
 * @param username 登录名（{@code identity.subject}）
 * @param password 明文密码，服务端认证后即抹除
 */
public record LoginRequestDto(
        @NotBlank(message = "username 不能为空")
        String username,
        @NotBlank(message = "password 不能为空")
        String password) {
}
