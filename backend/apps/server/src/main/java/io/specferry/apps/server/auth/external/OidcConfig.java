package io.specferry.apps.server.auth.external;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.Objects;

/**
 * 「OpenID Connect」类型的配置（docs/25 §3.3）：填了 {@code issuer} 就自动读取
 * {@code /.well-known/openid-configuration}，不用手填三个地址。走标准授权码流程（仅网页端），
 * 回调时校验 {@code state} 与 ID Token 签名。
 *
 * <p>客户端密钥不放在本配置里：经信封加密落在 {@code login_provider.secret_enc}，读取只返回「已设置」。
 *
 * @param issuer     对方的签发方地址（发现文档的基地址），只允许 http/https
 * @param clientId   客户端标识
 * @param scope      授权范围，缺省 {@code openid profile email}
 * @param mapping    字段对应：从 ID Token / 用户信息 JSON 里取账号标识、显示名、邮箱的点号路径
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OidcConfig(String issuer, String clientId, String scope, FieldMapping mapping)
        implements ProviderConfig {

    public static final String KIND = "OIDC";

    /** scope 缺省值（docs/25 §3.3 示例）。 */
    public static final String DEFAULT_SCOPE = "openid profile email";

    public OidcConfig {
        Objects.requireNonNull(issuer, "issuer must not be null");
        Objects.requireNonNull(clientId, "clientId must not be null");
        Objects.requireNonNull(mapping, "mapping must not be null");
    }

    @Override
    public String kind() {
        return KIND;
    }

    public String scopeOrDefault() {
        return scope == null || scope.isBlank() ? DEFAULT_SCOPE : scope.trim();
    }

    /**
     * 字段对应（点号路径）。
     *
     * @param subject     账号标识路径，缺省 {@code sub}
     * @param displayName 显示名路径，可为 null
     * @param email       邮箱路径，可为 null
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FieldMapping(String subject, String displayName, String email) {

        public String subjectOrDefault() {
            return subject == null || subject.isBlank() ? "sub" : subject.trim();
        }
    }
}
