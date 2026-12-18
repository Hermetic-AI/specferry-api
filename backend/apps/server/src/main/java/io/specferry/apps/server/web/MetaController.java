package io.specferry.apps.server.web;

import io.specferry.contract.Product;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 服务元信息。无需登录，供工作台与 Agent 配对前确认对端身份（docs/02 §1.2：本机首次显示站点完整 origin）。
 */
@RestController
public class MetaController {

    public static final String PATH = "/api/v1/meta";

    private static final String DEV_VERSION = "dev";

    private final String version;

    public MetaController(ObjectProvider<BuildProperties> buildProperties) {
        // 构建信息由 springBoot { buildInfo() } 生成；在 IDE 中直接运行时没有，回退为 dev
        this.version = buildProperties.stream().findAny().map(BuildProperties::getVersion).orElse(DEV_VERSION);
    }

    @GetMapping(PATH)
    public MetaResponse meta() {
        return new MetaResponse(Product.NAME, version, Product.API_VERSION);
    }

    /**
     * @param name       产品名
     * @param version    服务端版本
     * @param apiVersion API 路径版本
     */
    public record MetaResponse(String name, String version, String apiVersion) {
    }
}
