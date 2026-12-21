package io.specferry.apps.server.auth.external;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.policy.AuthenticationFailed;
import io.specferry.core.policy.ExternalIdentity;
import io.specferry.core.policy.ExternalLoginCommand;
import io.specferry.core.policy.IdentityConnector;

import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 「自定义登录接口」连接器（docs/25 §3.2、§4.4）：调用对方已有的「账号 + 密码」登录接口，按成功条件
 * 判定，取出令牌后调用用户信息接口，按字段对应读出账号标识、显示名、邮箱。
 *
 * <p>安全边界（docs/25 §4.5）：密码只在内存走一趟——摘要源数组组装完请求体即抹除；不跟随重定向
 * （避免把密码摘要带到第三处）；超时 5 秒；默认校验证书（不提供「信任所有证书」的开关）；凭据、
 * 密码摘要与令牌不写日志。
 *
 * <p>字段路径用点号，服务端经 Jackson {@code JsonNode.at()} 取值；失败对外统一 401
 * （{@link AuthenticationFailed}），原因码只进审计。
 */
public class CustomHttpConnector implements IdentityConnector {

    /** 审计原因码：对方明确拒绝（成功条件不满足 / 4xx）。 */
    public static final String REASON_REJECTED = "AUTH_EXTERNAL_REJECTED";

    /** 审计原因码：对方不可用、超时或返回不符合配置（含缺令牌字段、重定向）。 */
    public static final String REASON_UNAVAILABLE = "EXTERNAL_UNAVAILABLE";

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    private static final String JSON_MEDIA_TYPE = "application/json";

    private static final String FORM_MEDIA_TYPE = "application/x-www-form-urlencoded";

    private final CustomHttpConfig config;

    private final ObjectMapper objectMapper;

    private final HttpClient httpClient;

    private final Duration timeout;

    /** 生产构造：默认 5 秒超时、不跟随重定向、校验证书的 JDK HttpClient。 */
    public CustomHttpConnector(CustomHttpConfig config, ObjectMapper objectMapper) {
        this(config, objectMapper, defaultHttpClient(), DEFAULT_TIMEOUT);
    }

    /** 指定 HttpClient 与超时（测试与「测试连接」用，可注入短超时）。 */
    public CustomHttpConnector(CustomHttpConfig config, ObjectMapper objectMapper, HttpClient httpClient,
            Duration timeout) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
        this.timeout = Objects.requireNonNull(timeout, "timeout must not be null");
    }

    private static HttpClient defaultHttpClient() {
        // 默认校验证书；不跟随重定向（docs/25 §3.2：避免把密码摘要带到第三处）
        return HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(DEFAULT_TIMEOUT)
                .build();
    }

    @Override
    public ExternalIdentity verify(ExternalLoginCommand command) {
        char[] credential = command.credential();
        try {
            LoginOutcome outcome = login(command.providerCode(), command.username(), credential);
            JsonNode info;
            if (config.subjectFromInputOrDefault()) {
                // 账号标识取登录输入的账号（对方只回令牌）：不再调用户信息接口
                info = null;
            } else if (config.userInfo() == null) {
                // 账号标识直接从登录响应读（docs/25 §3.2）
                info = outcome.root();
            } else {
                // 令牌只用来取一次用户信息，用完即弃，不保存不回显（docs/25 §4.5）
                info = fetchUserInfo(outcome.token());
            }
            return mapIdentity(command.providerCode(), info, command.username());
        } finally {
            // 凭据只保留在内存，用完即抹（ExternalLoginCommand 契约）
            Arrays.fill(credential, '\0');
            command.destroy();
        }
    }

    /** 登录结果：完整响应（供账号标识映射读）与令牌原文（用完即弃）。 */
    public record LoginOutcome(JsonNode root, String token) {
    }

    // ------------------------------------------------------------------
    // 分步执行（verify 与管理端「测试连接」共用）
    // ------------------------------------------------------------------

    /**
     * 第一步：调用登录接口并检查成功条件。
     *
     * @return 登录响应根与令牌原文（令牌用完即弃）；没有配置令牌字段时令牌为 null
     * @throws AuthenticationFailed AUTH_EXTERNAL_REJECTED（对方拒绝）或 EXTERNAL_UNAVAILABLE（不可用/格式错）
     */
    public LoginOutcome login(String providerCode, String username, char[] credential) {
        CustomHttpConfig.LoginEndpoint login = config.login();
        boolean json = login.contentTypeOrDefault().equals("JSON");

        // 先按需算好摘要；源字节数组在 passwordDigests 内即抹，摘要值与请求体里的副本是
        // 不可变字符串（Java 无法就地清零），不落日志、随请求体一起交给 GC（docs/25 §4.5）
        Map<String, String> digests = needsPasswordDigest(login) ? passwordDigests(credential) : Map.of();
        String body = json ? buildJsonBody(login, username, credential, digests)
                : buildFormBody(login, username, credential, digests);

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(login.url()))
                .timeout(timeout)
                .header("Content-Type", json ? JSON_MEDIA_TYPE : FORM_MEDIA_TYPE)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (login.headers() != null) {
            login.headers().forEach(builder::header);
        }
        HttpResponse<String> response = send(builder.build());

        if (response.statusCode() >= 300) {
            // 302 不跟随也到这里（Redirect.NEVER 把 3xx 原样返回）：4xx/3xx 按对方拒绝，5xx 按不可用
            throw new AuthenticationFailed(response.statusCode() < 500 ? REASON_REJECTED : REASON_UNAVAILABLE);
        }
        JsonNode root = parse(response.body());
        if (!successMet(root)) {
            throw new AuthenticationFailed(REASON_REJECTED);
        }
        if (config.token() == null || isBlank(config.token().path())) {
            return new LoginOutcome(root, null);
        }
        JsonNode tokenNode = at(root, config.token().path());
        if (tokenNode == null || tokenNode.isNull() || tokenNode.asText().isBlank()) {
            // 登录成功但响应里没有约定的令牌字段：返回不符合配置
            throw new AuthenticationFailed(REASON_UNAVAILABLE);
        }
        return new LoginOutcome(root, tokenNode.asText());
    }

    /**
     * 第二步：带令牌调用用户信息接口。没有配置时返回 null（账号标识直接从登录响应读）。
     *
     * @throws AuthenticationFailed 对方拒绝（4xx）或不可用（超时/5xx/不是 JSON）
     */
    public JsonNode fetchUserInfo(String token) {
        CustomHttpConfig.UserInfoEndpoint info = config.userInfo();
        if (info == null) {
            return null;
        }
        String tokenValue = info.tokenPrefixOrEmpty() + token;
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(buildUriWithToken(info, tokenValue)))
                .timeout(timeout)
                .GET();
        if (info.tokenInOrDefault() == CustomHttpConfig.TokenIn.HEADER) {
            builder.header(info.tokenNameOrDefault(), tokenValue);
        }
        HttpResponse<String> response = send(builder.build());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new AuthenticationFailed(
                    response.statusCode() < 500 ? REASON_REJECTED : REASON_UNAVAILABLE);
        }
        return parse(response.body());
    }

    /**
     * 第三步：字段对应，得到第三方身份。
     *
     * @param info 用户信息响应，或未配置用户信息接口时的登录响应根；subjectFromInput 时忽略并取输入账号
     * @param inputUsername 登录时输入的账号（subjectFromInput=true 时作为账号标识）
     * @throws AuthenticationFailed EXTERNAL_UNAVAILABLE（账号标识缺失）
     */
    public ExternalIdentity mapIdentity(String providerCode, JsonNode info, String inputUsername) {
        CustomHttpConfig.FieldMapping mapping = config.mapping();
        String subject = config.subjectFromInputOrDefault() ? inputUsername
                : info == null ? null : textAt(info, mapping.subject());
        if (subject == null || subject.isBlank()) {
            throw new AuthenticationFailed(REASON_UNAVAILABLE);
        }
        String displayName = info == null || mapping == null || isBlank(mapping.displayName()) ? null
                : textAt(info, mapping.displayName());
        String email = info == null || mapping == null || isBlank(mapping.email()) ? null
                : textAt(info, mapping.email());
        return new ExternalIdentity(LoginProviderService.ISSUER_PREFIX + providerCode, subject, displayName, email);
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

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

    private static boolean needsPasswordDigest(CustomHttpConfig.LoginEndpoint login) {
        return login.fields() != null && login.fields().stream()
                .anyMatch(field -> field.from() == CustomHttpConfig.ValueFrom.PASSWORD_SHA256_HEX_UPPER
                        || field.from() == CustomHttpConfig.ValueFrom.PASSWORD_SHA256_HEX_LOWER
                        || field.from() == CustomHttpConfig.ValueFrom.PASSWORD_MD5);
    }

    /**
     * 密码摘要（docs/25 §3.2：摘要是一个选项，不是一段代码）：SHA-256 大写/小写十六进制、MD5，
     * 由 SpecFerry 服务端计算。源字节数组用完即抹。
     */
    private Map<String, String> passwordDigests(char[] credential) {
        byte[] bytes = new String(credential).getBytes(StandardCharsets.UTF_8);
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] sha = sha256.digest(bytes);
            Map<String, String> digests = new LinkedHashMap<>();
            digests.put("SHA256_UPPER", hex(sha).toUpperCase(Locale.ROOT));
            digests.put("SHA256_LOWER", hex(sha));
            digests.put("MD5", hex(MessageDigest.getInstance("MD5").digest(bytes)));
            return digests;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 缺少摘要算法实现", e);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private static String hex(byte[] bytes) {
        return String.format("%064x", new BigInteger(1, bytes));
    }

    private String buildJsonBody(CustomHttpConfig.LoginEndpoint login, String username, char[] credential,
            Map<String, String> digests) {
        ObjectNode body = objectMapper.createObjectNode();
        if (login.fields() != null) {
            for (CustomHttpConfig.InputField field : login.fields()) {
                body.put(field.name(), fieldValue(field, username, credential, digests));
            }
        }
        return body.toString();
    }

    private String buildFormBody(CustomHttpConfig.LoginEndpoint login, String username, char[] credential,
            Map<String, String> digests) {
        StringBuilder form = new StringBuilder();
        if (login.fields() != null) {
            for (CustomHttpConfig.InputField field : login.fields()) {
                if (form.length() > 0) {
                    form.append('&');
                }
                form.append(URLEncoder.encode(field.name(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(fieldValue(field, username, credential, digests),
                                StandardCharsets.UTF_8));
            }
        }
        return form.toString();
    }

    /** 请求字段取值（docs/25 §3.2）：只有账号、密码（含摘要方式）、固定值三种，不做表达式。 */
    private String fieldValue(CustomHttpConfig.InputField field, String username, char[] credential,
            Map<String, String> digests) {
        return switch (field.from()) {
            case USERNAME -> username == null ? "" : username;
            case PASSWORD -> credential == null ? "" : new String(credential);
            case PASSWORD_SHA256_HEX_UPPER -> digests.getOrDefault("SHA256_UPPER", "");
            case PASSWORD_SHA256_HEX_LOWER -> digests.getOrDefault("SHA256_LOWER", "");
            case PASSWORD_MD5 -> digests.getOrDefault("MD5", "");
            case FIXED -> field.value() == null ? "" : field.value();
        };
    }

    private String buildUriWithToken(CustomHttpConfig.UserInfoEndpoint info, String tokenValue) {
        if (info.tokenInOrDefault() != CustomHttpConfig.TokenIn.QUERY) {
            return info.url();
        }
        String separator = info.url().contains("?") ? "&" : "?";
        return info.url() + separator
                + URLEncoder.encode(info.tokenNameOrDefault(), StandardCharsets.UTF_8)
                + '=' + URLEncoder.encode(tokenValue, StandardCharsets.UTF_8);
    }

    /** 成功条件（docs/25 §3.2）：某字段等于某值，唯一形式；不满足一律当失败处理。 */
    private boolean successMet(JsonNode root) {
        JsonNode value = at(root, config.success().path());
        return value != null && !value.isNull() && Objects.equals(value.asText(), config.success().equals());
    }

    private JsonNode parse(String body) {
        try {
            return objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (IOException e) {
            throw new AuthenticationFailed(REASON_UNAVAILABLE, e);
        }
    }

    /** 点号路径取值：{@code data.token} → JSON Pointer {@code /data/token}，路径缺失返回 null。 */
    static JsonNode at(JsonNode root, String dotPath) {
        if (root == null || isBlank(dotPath)) {
            return null;
        }
        StringBuilder pointer = new StringBuilder();
        for (String part : dotPath.split("\\.")) {
            if (part.isEmpty()) {
                return null;
            }
            pointer.append('/').append(part);
        }
        JsonNode value = root.at(pointer.toString());
        return value.isMissingNode() ? null : value;
    }

    static String textAt(JsonNode root, String dotPath) {
        JsonNode value = at(root, dotPath);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
