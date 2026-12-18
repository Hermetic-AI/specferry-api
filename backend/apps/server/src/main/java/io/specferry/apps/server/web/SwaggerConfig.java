package io.specferry.apps.server.web;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Swagger UI 展示的 OpenAPI 元信息。
 *
 * <p>接口文档页：{@code /docs}（重定向到 {@code /swagger-ui/index.html}），
 * 机器可读文档：{@code /v3/api-docs}。两者在 {@code SecurityConfig} 中匿名放行。
 */
@Configuration(proxyBeanMethods = false)
public class SwaggerConfig {

    @Bean
    OpenAPI specFerryOpenApi() {
        return new OpenAPI().info(new Info()
                .title("SpecFerry API")
                .version("0.1.0")
                .description("SpecFerry 平台后端 API。登录后通过会话 Cookie 访问受保护接口；"
                        + "写操作需先获取 XSRF-TOKEN Cookie 并在 X-XSRF-TOKEN 请求头回传。"));
    }
}
