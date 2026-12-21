package io.specferry.apps.server.web;

import io.specferry.apps.server.auth.external.LoginProviderService;
import io.specferry.apps.server.service.InstanceSettingService;
import io.specferry.contract.Product;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 服务元信息。无需登录，供工作台与 Agent 配对前确认对端身份（docs/02 §1.2：本机首次显示站点完整 origin）。
 * docs/24 §4.3：匿名返回开放注册开关，登录页据此决定是否显示「注册账号」。
 * docs/25 §4.3：匿名返回已启用的第三方登录入口（loginProviders），登录页据此渲染入口。
 */
@RestController
public class MetaController {

    public static final String PATH = "/api/v1/meta";

    private static final String DEV_VERSION = "dev";

    private final String version;

    private final ObjectProvider<InstanceSettingService> settings;

    /** 登录方式读取（匿名可用）；服务缺席（免库上下文）时回退空列表。 */
    private final ObjectProvider<LoginProviderService> loginProviders;

    private final boolean allowRegisterDefault;

    public MetaController(ObjectProvider<BuildProperties> buildProperties,
            ObjectProvider<InstanceSettingService> settings,
            ObjectProvider<LoginProviderService> loginProviders,
            @Value("${specferry.auth.allow-register:false}") boolean allowRegisterDefault) {
        // 构建信息由 springBoot { buildInfo() } 生成；在 IDE 中直接运行时没有，回退为 dev
        this.version = buildProperties.stream().findAny().map(BuildProperties::getVersion).orElse(DEV_VERSION);
        this.settings = settings;
        this.loginProviders = loginProviders;
        this.allowRegisterDefault = allowRegisterDefault;
    }

    @GetMapping(PATH)
    public MetaResponse meta() {
        InstanceSettingService settingService = settings.getIfAvailable();
        boolean allowRegister = settingService != null ? settingService.allowRegister() : allowRegisterDefault;
        LoginProviderService providerService = loginProviders.getIfAvailable();
        List<LoginProviderService.ProviderEntry> entries = providerService == null
                ? List.of() : providerService.listEnabled();
        return new MetaResponse(Product.NAME, version, Product.API_VERSION, allowRegister, entries);
    }

    /**
     * @param name           产品名
     * @param version        服务端版本
     * @param apiVersion     API 路径版本
     * @param allowRegister  开放注册是否开启（docs/24 §4.3）
     * @param loginProviders 已启用的第三方登录入口（docs/25 §4.3），登录页据此渲染入口
     */
    public record MetaResponse(String name, String version, String apiVersion, boolean allowRegister,
            List<LoginProviderService.ProviderEntry> loginProviders) {
    }
}
