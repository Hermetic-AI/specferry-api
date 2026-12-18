package io.specferry.apps.server.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 引导码兑换请求体（docs/04 §1）。
 *
 * @param code        一次性引导码（AdminTool 生成）
 * @param username    实例管理员登录名
 * @param password    密码，至少 3 位
 * @param displayName 展示名
 */
public record BootstrapRequestDto(
        @NotBlank(message = "code 不能为空")
        String code,
        @NotBlank(message = "username 不能为空")
        @Pattern(regexp = "[A-Za-z0-9._-]{2,64}", message = "username 须为 2–64 位字母、数字、点、下划线或连字符")
        String username,
        @NotBlank(message = "password 不能为空")
        @Size(min = BootstrapRequestDto.MIN_PASSWORD_LENGTH, max = 128, message = "password 长度须为 {min}–{max} 位")
        String password,
        @NotBlank(message = "displayName 不能为空")
        @Size(max = 255, message = "displayName 最长 255 字符")
        String displayName) {

    /** 与 {@code BootstrapServiceImpl} 的服务级校验共用同一常量。 */
    public static final int MIN_PASSWORD_LENGTH = BootstrapServiceImpl.MIN_PASSWORD_LENGTH;
}
