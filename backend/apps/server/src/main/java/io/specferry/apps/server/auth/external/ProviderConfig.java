package io.specferry.apps.server.auth.external;

/**
 * 登录方式的接口配置（docs/25 §3）：按 {@code kind} 区分的结构化记录，经 Jackson 序列化为
 * {@code login_provider.config_json}。开源仓库只有两种内置类型，一切接入信息都是配置，不写代码。
 */
public sealed interface ProviderConfig permits CustomHttpConfig, OidcConfig {

    /** 配置对应的登录方式类型编码：{@code CUSTOM_HTTP} 或 {@code OIDC}。 */
    String kind();
}
