package io.specferry.apps.server.auth.external;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;
import java.util.Map;

/**
 * 部署配置预置的登录方式（docs/25 §4.4）：公司版如果不想到页面上点一遍，可以在部署配置里写
 * {@code specferry.auth.providers}，启动时按 {@code code} 幂等导入（页面上显示为「由部署配置维护」，
 * 只能停用，不能编辑或删除）。
 *
 * <p>接口配置来自 {@code config-file}（文件路径，推荐挂 Compose secrets）或 {@code config-inline}
 * （直接内联）；密钥类的值经环境变量或 Compose secrets 提供，不落配置文件。示例一律用
 * {@code sso.example.com} 这样的占位地址。
 */
@ConfigurationProperties("specferry.auth")
public record LoginProviderProperties(List<ProviderPreset> providers) {

    public LoginProviderProperties {
        providers = providers == null ? List.of() : providers;
    }

    /**
     * 一条预置。
     *
     * @param code         路径标识
     * @param kind         CUSTOM_HTTP / OIDC
     * @param displayName  登录页按钮文字
     * @param enabled      导入后是否启用
     * @param sortOrder    登录页入口排序
     * @param managedBy    固定 FILE（由部署配置维护）
     * @param configFile   接口配置 JSON 文件路径（docs/25 §3.2 / §3.3）
     * @param configInline 接口配置（与 config-file 二选一）
     * @param secret       客户端密钥（仅 OIDC 需要；经环境变量注入，信封加密保存）
     * @param provision    新用户默认设置（space 即 joinSpace，对齐 docs/25 §4.4 示例的键名）
     */
    public record ProviderPreset(String code, String kind, String displayName, Boolean enabled, Integer sortOrder,
            String managedBy, String configFile, Map<String, Object> configInline, String secret,
            PresetProvision provision) {
    }

    /**
     * 预置的新用户默认设置：键名对齐 docs/25 §4.4 示例（{@code space}/{@code space-role}/
     * {@code project-role}/{@code auto-create}），导入时映射为 {@link ProvisionConfig}。
     */
    public record PresetProvision(Boolean autoCreate, Boolean syncProfile, String space, String spaceRole,
            String projectRole) {

        public ProvisionConfig toProvisionConfig() {
            return new ProvisionConfig(autoCreate, syncProfile, space, spaceRole, projectRole);
        }
    }
}
