package io.specferry.apps.server.auth.external;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.Objects;

/**
 * 新用户的默认设置（docs/25 §3.4）：每种登录方式各一份，与接口配置分开存
 * （{@code login_provider.provision_json}）。
 *
 * <p>自动创建的账号：状态正常、没有本地密码、平台角色固定为无（第三方登录不会让任何人自动成为
 * 平台管理员）、不建个人空间（个人空间依赖本地 identity）。按默认设置加入指定空间并给空间内
 * 项目角色；配置的空间不存在或角色无效时跳过该默认项并记日志，不阻断登录。
 *
 * @param autoCreate  第一次登录时没有账号是否自动创建（默认开）
 * @param syncProfile 每次登录同步显示名和邮箱（默认开）
 * @param joinSpace   默认加入的空间 slug，空为不加入
 * @param spaceRole   空间角色 code（SPACE 层），空为不授予
 * @param projectRole 空间内项目角色 code（PROJECT 层），空为不授予
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ProvisionConfig(Boolean autoCreate, Boolean syncProfile, String joinSpace,
        String spaceRole, String projectRole) {

    public ProvisionConfig {
        Objects.requireNonNull(autoCreate == null ? Boolean.TRUE : autoCreate);
        joinSpace = joinSpace == null || joinSpace.isBlank() ? null : joinSpace.trim();
        spaceRole = spaceRole == null || spaceRole.isBlank() ? null : spaceRole.trim();
        projectRole = projectRole == null || projectRole.isBlank() ? null : projectRole.trim();
    }

    /** 未配置时的默认：自动创建、同步资料、不加入空间。 */
    public static ProvisionConfig defaults() {
        return new ProvisionConfig(Boolean.TRUE, Boolean.TRUE, null, null, null);
    }

    public boolean autoCreateOrDefault() {
        return autoCreate == null || autoCreate;
    }

    public boolean syncProfileOrDefault() {
        return syncProfile == null || syncProfile;
    }
}
