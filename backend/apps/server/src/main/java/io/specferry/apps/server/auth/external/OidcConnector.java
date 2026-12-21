package io.specferry.apps.server.auth.external;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import io.specferry.core.policy.AuthenticationFailed;
import io.specferry.core.policy.ExternalIdentity;
import io.specferry.core.policy.ExternalLoginCommand;
import io.specferry.core.policy.IdentityConnector;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * OpenID Connect 连接器（docs/25 §3.3、§4.4 第二批）：填了 {@code issuer} 就自动读取
 * {@code /.well-known/openid-configuration}；走标准授权码流程（仅网页端）。
 *
 * <ul>
 *   <li>{@code start}：生成一次性 {@code state} 放进 HttpOnly、SameSite=Lax、10 分钟有效的 Cookie，
 *       302 到对方授权页——顶层跳转回来时浏览器会带上它。</li>
 *   <li>{@code callback}：校验 {@code state}、用授权码换令牌、校验 ID Token 签名与 iss/aud/exp，
 *       缺字段时用 userinfo 补充，按字段对应读出账号标识、显示名、邮箱。</li>
 *   <li>客户端密钥经信封加密保存（{@code login_provider.secret_enc}），只在令牌交换时解出使用，
 *       不写日志；令牌用完即弃，不保存、不回显。</li>
 * </ul>
 *
 * <p>失败对外统一 401，原因码只进审计（与自定义登录接口同一套）。
 */
public class OidcConnector implements IdentityConnector {

    /** state 一次性 Cookie 的名字前缀（按 provider 区分）：{@code specferry.oidc.<code>}。 */
    public static final String STATE_COOKIE_PREFIX = "specferry.oidc.";

    /** state Cookie 有效期：10 分钟（docs/25 §3.3）。 */
    public static final Duration STATE_COOKIE_MAX_AGE = Duration.ofMinutes(10);

    /** 与 {@link CustomHttpConnector} 同一套审计原因码。 */
    public static final String REASON_REJECTED = CustomHttpConnector.REASON_REJECTED;
    public static final String REASON_UNAVAILABLE = CustomHttpConnector.REASON_UNAVAILABLE;

    private final OidcConfig config;

    private final String clientSecret;

    private final ObjectMapper objectMapper;

    private final HttpClient httpClient;

    private final Duration timeout;

    private final SecureRandom secureRandom = new SecureRandom();

    public OidcConnector(OidcConfig config, String clientSecret, ObjectMapper objectMapper) {
        this(config, clientSecret, objectMapper, HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.ALWAYS)
                .connectTimeout(Duration.ofSeconds(5))
                .build(), Duration.ofSeconds(5));
    }

    /** 指定 HttpClient 与超时（测试用）。 */
    public OidcConnector(OidcConfig config, String clientSecret, ObjectMapper objectMapper, HttpClient httpClient,
            Duration timeout) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.clientSecret = clientSecret;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.timeout = Objects.requireNonNull(timeout, "timeout must not be null");
    }

    // ------------------------------------------------------------------
    // 发现
    // ------------------------------------------------------------------

    /** 读取发现文档（{@code /.well-known/openid-configuration}）。 */
    public JsonNode discover() {
        String url = config.issuer() + "/.well-known/openid-configuration";
        HttpResponse<String> response = send(HttpRequest.newBuilder()
                .uri(URI.create(url)).timeout(timeout).GET().build());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new AuthenticationFailed(REASON_UNAVAILABLE);
        }
        JsonNode document = parse(response.body());
        if (at(document, "authorization_endpoint").asText("").isBlank()
                || at(document, "token_endpoint").asText("").isBlank()) {
            throw new AuthenticationFailed(REASON_UNAVAILABLE);
        }
        return document;
    }

    // ------------------------------------------------------------------
    // start：302 到对方授权页
    // ------------------------------------------------------------------

    /** start 结果：授权页地址与要下发的一次性 Cookie。 */
    public record AuthorizationRequest(String authorizeUrl, org.springframework.http.ResponseCookie stateCookie) {
    }

    /**
     * 组装授权跳转：生成一次性 state，放进 HttpOnly、SameSite=Lax、10 分钟的 Cookie，返回对方授权页
     * 地址。一次性 state 同时承担 CSRF 与「回调只能用一次」的防护，不再单发 nonce。
     *
     * @param discovery    发现文档（{@link #discover()}）
     * @param redirectUri  回调地址（由当前请求拼出）
     * @param providerCode 登录方式标识（state Cookie 按 provider 区分）
     */
    public AuthorizationRequest start(JsonNode discovery, String redirectUri, String providerCode) {
        String state = randomToken();
        String url = at(discovery, "authorization_endpoint").asText()
                + (at(discovery, "authorization_endpoint").asText().contains("?") ? '&' : '?')
                + form(new LinkedHashMap<>() {{
                    put("response_type", "code");
                    put("client_id", config.clientId());
                    put("redirect_uri", redirectUri);
                    put("scope", config.scopeOrDefault());
                    put("state", state);
                }});
        org.springframework.http.ResponseCookie cookie = org.springframework.http.ResponseCookie
                .from(stateCookieName(providerCode), state)
                .httpOnly(true)
                .sameSite("Lax")
                .maxAge(STATE_COOKIE_MAX_AGE)
                .path("/")
                .build();
        return new AuthorizationRequest(url, cookie);
    }

    // ------------------------------------------------------------------
    // callback：换令牌 → 校验 → 外部身份
    // ------------------------------------------------------------------

    /**
     * 授权码流程：校验 state（与 Cookie 一次性比对）→ 换令牌 → 校验 ID Token 签名与 iss/aud/exp →
     * 缺字段用 userinfo 补充 → 字段对应。
     *
     * @param discovery        发现文档
     * @param code             回调带来的一次性授权码
     * @param stateParam       回调带来的 state
     * @param stateCookieValue Cookie 里的 state；null 或不匹配一律拒绝
     * @param redirectUri      与 start 一致的回调地址
     * @return 外部身份（签发方 provider:&lt;providerCode&gt;）；调用方负责让 state Cookie 失效（一次性）
     */
    public ExternalIdentity callback(String providerCode, JsonNode discovery, String code, String stateParam,
            String stateCookieValue, String redirectUri) {
        if (stateCookieValue == null || stateCookieValue.isBlank() || !Objects.equals(stateParam, stateCookieValue)) {
            throw new AuthenticationFailed(REASON_REJECTED);
        }
        String tokenEndpoint = at(discovery, "token_endpoint").asText();
        String body = form(new LinkedHashMap<>() {{
            put("grant_type", "authorization_code");
            put("code", code);
            put("redirect_uri", redirectUri);
            put("client_id", config.clientId());
            if (clientSecret != null && !clientSecret.isBlank()) {
                put("client_secret", clientSecret);
            }
        }});
        HttpResponse<String> response = send(HttpRequest.newBuilder()
                .uri(URI.create(tokenEndpoint))
                .timeout(timeout)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new AuthenticationFailed(REASON_REJECTED);
        }
        JsonNode tokens = parse(response.body());
        String idToken = at(tokens, "id_token").asText("");
        if (idToken.isBlank()) {
            throw new AuthenticationFailed(REASON_UNAVAILABLE);
        }
        JWTClaimsSet claims = verifyIdToken(idToken, at(discovery, "jwks_uri").asText(""));

        JsonNode claimsJson = objectMapper.valueToTree(claims.getClaims());
        String subject = textAt(claimsJson, config.mapping().subjectOrDefault());
        JsonNode info = null;
        // ID Token 缺字段时用 userinfo 补充（docs/25 §3.3）
        String userinfoEndpoint = at(discovery, "userinfo_endpoint").asText("");
        boolean needsUserInfo = subject == null || subject.isBlank()
                || (!isBlank(config.mapping().displayName()) && textAt(claimsJson, config.mapping().displayName()) == null)
                || (!isBlank(config.mapping().email()) && textAt(claimsJson, config.mapping().email()) == null);
        if (needsUserInfo && !userinfoEndpoint.isBlank()) {
            info = fetchUserInfo(userinfoEndpoint, at(tokens, "access_token").asText(""));
            if (info != null && (subject == null || subject.isBlank())) {
                subject = textAt(info, config.mapping().subjectOrDefault());
            }
        }
        JsonNode merged = merge(claimsJson, info);
        String displayName = isBlank(config.mapping().displayName()) ? null
                : textAt(merged, config.mapping().displayName());
        String email = isBlank(config.mapping().email()) ? null : textAt(merged, config.mapping().email());
        if (subject == null || subject.isBlank()) {
            throw new AuthenticationFailed(REASON_UNAVAILABLE);
        }
        return new ExternalIdentity(LoginProviderService.ISSUER_PREFIX + providerCode, subject, displayName, email);
    }

    /** 端口方法：OIDC 走 start/callback 授权码流程，不支持账号密码式 verify。 */
    @Override
    public ExternalIdentity verify(ExternalLoginCommand command) {
        throw new UnsupportedOperationException("OIDC 走 start/callback 授权码流程，不支持账号密码 verify");
    }

    /** state Cookie 名（按 provider code 区分，HttpOnly + SameSite=Lax + 10 分钟一次性）。 */
    public static String stateCookieName(String providerCode) {
        return STATE_COOKIE_PREFIX + providerCode;
    }

    // ------------------------------------------------------------------
    // ID Token 校验
    // ------------------------------------------------------------------

    /**
     * 校验 ID Token：签名（RS 系走 JWKS，HS256 用客户端密钥）、iss 等于配置的签发方、aud 包含
     * clientId、exp 未过期。回调只能用一次由 state 一次性比对保证。
     */
    private JWTClaimsSet verifyIdToken(String idToken, String jwksUri) {
        SignedJWT signed;
        JWTClaimsSet claims;
        try {
            signed = SignedJWT.parse(idToken);
            claims = signed.getJWTClaimsSet();
        } catch (ParseException e) {
            throw new AuthenticationFailed(REASON_UNAVAILABLE, e);
        }
        if (!verifySignature(signed, jwksUri)) {
            throw new AuthenticationFailed(REASON_REJECTED);
        }
        // iss：与配置的签发方一致（末尾斜杠归一）
        String expectedIssuer = config.issuer().endsWith("/")
                ? config.issuer().substring(0, config.issuer().length() - 1) : config.issuer();
        String actualIssuer = claims.getIssuer() == null ? "" : claims.getIssuer().endsWith("/")
                ? claims.getIssuer().substring(0, claims.getIssuer().length() - 1) : claims.getIssuer();
        if (!expectedIssuer.equalsIgnoreCase(actualIssuer)) {
            throw new AuthenticationFailed(REASON_REJECTED);
        }
        // aud：包含 clientId
        List<String> audience = claims.getAudience();
        if (audience == null || audience.stream().noneMatch(config.clientId()::equals)) {
            throw new AuthenticationFailed(REASON_REJECTED);
        }
        // exp：已过期拒绝（留 30 秒钟表偏差）
        Date expiration = claims.getExpirationTime();
        if (expiration == null || expiration.toInstant().isBefore(Instant.now().minusSeconds(30))) {
            throw new AuthenticationFailed(REASON_REJECTED);
        }
        return claims;
    }

    private boolean verifySignature(SignedJWT signed, String jwksUri) {
        JWSAlgorithm algorithm = signed.getHeader().getAlgorithm();
        try {
            JWSVerifier verifier;
            if (JWSAlgorithm.HS256.equals(algorithm) || JWSAlgorithm.HS384.equals(algorithm)
                    || JWSAlgorithm.HS512.equals(algorithm)) {
                if (clientSecret == null || clientSecret.isBlank()) {
                    return false;
                }
                verifier = new MACVerifier(clientSecret);
            } else {
                if (jwksUri == null || jwksUri.isBlank()) {
                    return false;
                }
                JWKSet jwkSet = JWKSet.parse(fetch(jwksUri));
                JWK jwk = jwkSet.getKeyByKeyId(signed.getHeader().getKeyID());
                if (jwk == null) {
                    // 没有 kid 时取第一把匹配算法的 RSA 键
                    List<JWK> keys = jwkSet.getKeys().stream()
                            .filter(k -> k.getKeyType().getValue().equals("RSA")).toList();
                    if (keys.isEmpty()) {
                        return false;
                    }
                    jwk = keys.get(0);
                }
                if (!(jwk instanceof com.nimbusds.jose.jwk.RSAKey rsaKey)) {
                    return false;
                }
                verifier = new RSASSAVerifier(rsaKey.toRSAPublicKey());
            }
            return signed.verify(verifier);
        } catch (Exception e) {
            // JWKS 拉取失败或密钥不匹配：按对方不可用处理
            throw new AuthenticationFailed(REASON_UNAVAILABLE, e);
        }
    }

    private String fetch(String url) {
        HttpResponse<String> response = send(HttpRequest.newBuilder()
                .uri(URI.create(url)).timeout(timeout).GET().build());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new AuthenticationFailed(REASON_UNAVAILABLE);
        }
        return response.body();
    }

    private JsonNode fetchUserInfo(String userinfoEndpoint, String accessToken) {
        if (accessToken == null || accessToken.isBlank()) {
            return null;
        }
        HttpResponse<String> response = send(HttpRequest.newBuilder()
                .uri(URI.create(userinfoEndpoint))
                .timeout(timeout)
                .header("Authorization", "Bearer " + accessToken)
                .GET().build());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            return null;
        }
        return parse(response.body());
    }

    private JsonNode merge(JsonNode base, JsonNode extra) {
        if (extra == null || !extra.isObject()) {
            return base;
        }
        try {
            com.fasterxml.jackson.databind.node.ObjectNode merged = objectMapper.createObjectNode();
            merged.setAll((com.fasterxml.jackson.databind.node.ObjectNode) base);
            com.fasterxml.jackson.databind.node.ObjectNode extraNode =
                    (com.fasterxml.jackson.databind.node.ObjectNode) extra;
            extraNode.fields().forEachRemaining(entry -> {
                if (!merged.has(entry.getKey())) {
                    merged.set(entry.getKey(), entry.getValue());
                }
            });
            return merged;
        } catch (Exception e) {
            return base;
        }
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private String randomToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String form(Map<String, String> params) {
        StringBuilder builder = new StringBuilder();
        params.forEach((name, value) -> {
            if (value == null) {
                return;
            }
            if (builder.length() > 0) {
                builder.append('&');
            }
            builder.append(URLEncoder.encode(name, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
        });
        return builder.toString();
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.net.http.HttpTimeoutException e) {
            throw new AuthenticationFailed(REASON_UNAVAILABLE, e);
        } catch (IOException e) {
            throw new AuthenticationFailed(REASON_UNAVAILABLE, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AuthenticationFailed(REASON_UNAVAILABLE, e);
        }
    }

    private JsonNode parse(String body) {
        try {
            return objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (IOException e) {
            throw new AuthenticationFailed(REASON_UNAVAILABLE, e);
        }
    }

    private static JsonNode at(JsonNode root, String path) {
        if (root == null || path == null || path.isBlank()) {
            return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
        }
        return root.at("/" + path.replace('.', '/'));
    }

    private static String textAt(JsonNode root, String dotPath) {
        JsonNode value = at(root, dotPath);
        return value == null || value.isNull() || value.isMissingNode() ? null : value.asText();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
