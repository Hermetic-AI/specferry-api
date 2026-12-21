package io.specferry.apps.server.auth.external;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 「自定义登录接口」类型的配置（docs/25 §3.2）：对方已有一个「账号 + 密码」登录接口，返回一个
 * 令牌和一个取用户信息的接口。字段路径用点号（服务端经 Jackson {@code JsonNode.at()} 取值），
 * 密码处理是一个选项而不是一段代码。
 *
 * @param login            登录请求：地址、方法、内容格式、字段取值与固定请求头
 * @param success          成功条件：某字段等于某值（唯一形式，不满足一律失败）
 * @param errorMessage     失败说明字段，只用来写审计，不显示给登录的人
 * @param token            令牌字段；配置了用户信息接口时用它携带令牌
 * @param userInfo         用户信息接口；缺省（null）时账号标识直接从登录响应读（mapping.subject）
 * @param mapping          字段对应：账号标识必填，显示名与邮箱可选
 * @param subjectFromInput 账号标识直接取登录时输入的账号。给「登录接口只回令牌、不给身份」的对端用：
 *                         对方已经校验了这对账号+密码，SpecFerry 用输入账号开户即可；此时不再调
 *                         用户信息接口，mapping 可整体省略
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CustomHttpConfig(LoginEndpoint login, SuccessCondition success, ErrorField errorMessage,
        TokenField token, UserInfoEndpoint userInfo, FieldMapping mapping,
        Boolean subjectFromInput) implements ProviderConfig {

    public static final String KIND = "CUSTOM_HTTP";

    public CustomHttpConfig {
        boolean fromInput = Boolean.TRUE.equals(subjectFromInput);
        Objects.requireNonNull(login, "login must not be null");
        Objects.requireNonNull(success, "success must not be null");
        if (!fromInput) {
            Objects.requireNonNull(mapping, "mapping must not be null（对方只回令牌时可用 subjectFromInput=true）");
        }
        if (userInfo == null && !fromInput
                && (mapping == null || mapping.subject() == null || mapping.subject().isBlank())) {
            throw new IllegalArgumentException("没有用户信息接口时，登录响应的映射必须提供 subject 路径");
        }
    }

    /** 账号标识是否取自登录输入（见 {@link #subjectFromInput}）。 */
    public boolean subjectFromInputOrDefault() {
        return Boolean.TRUE.equals(subjectFromInput);
    }

    @Override
    public String kind() {
        return KIND;
    }

    /**
     * 登录请求端点。
     *
     * @param method      HTTP 方法，缺省 POST
     * @param url         登录地址，只允许 http/https
     * @param contentType JSON 或 FORM，缺省 JSON
     * @param fields      请求字段：取值只有账号、密码（含摘要方式）、固定值三种
     * @param headers     固定请求头，可为 null
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record LoginEndpoint(String method, String url, String contentType, List<InputField> fields,
            Map<String, String> headers) {

        public String methodOrDefault() {
            return method == null || method.isBlank() ? "POST" : method.trim().toUpperCase(Locale.ROOT);
        }

        public String contentTypeOrDefault() {
            return contentType == null || contentType.isBlank() ? "JSON" : contentType.trim().toUpperCase(Locale.ROOT);
        }
    }

    /** 请求字段取值来源（docs/25 §3.2：不提供任意表达式，也不做字符串拼接）。 */
    public enum ValueFrom {
        /** 用户输入的账号原样。 */
        USERNAME,
        /** 密码原样（不建议：意味着 SpecFerry 到对方传明文）。 */
        PASSWORD,
        /** SHA-256 大写十六进制摘要，服务端计算。 */
        PASSWORD_SHA256_HEX_UPPER,
        /** SHA-256 小写十六进制摘要，服务端计算。 */
        PASSWORD_SHA256_HEX_LOWER,
        /** MD5 小写十六进制摘要，服务端计算（兼容存量系统）。 */
        PASSWORD_MD5,
        /** 固定值，取 {@code value}。 */
        FIXED
    }

    /**
     * @param name  对方接口的字段名
     * @param from  取值来源
     * @param value {@code from=FIXED} 时的固定值
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record InputField(String name, ValueFrom from, String value) {

        public boolean requiresValue() {
            return from == ValueFrom.FIXED;
        }

        public boolean consumesPassword() {
            return from == ValueFrom.PASSWORD || from == ValueFrom.PASSWORD_SHA256_HEX_UPPER
                    || from == ValueFrom.PASSWORD_SHA256_HEX_LOWER || from == ValueFrom.PASSWORD_MD5;
        }
    }

    /**
     * @param path   成功判定字段（点号路径）
     * @param equals 期望值，文本比较
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SuccessCondition(String path, String equals) {
    }

    /**
     * @param path 失败说明字段（点号路径），只进审计
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ErrorField(String path) {
    }

    /**
     * @param path 令牌字段（点号路径）
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TokenField(String path) {
    }

    /** 令牌放置方式。 */
    public enum TokenIn {
        /** 放请求头：{@code <tokenName>: <tokenPrefix><token>}。 */
        HEADER,
        /** 放查询参数：{@code ?<tokenName>=<tokenPrefix><token>}。 */
        QUERY
    }

    /**
     * 用户信息接口。
     *
     * @param method      HTTP 方法，缺省 GET
     * @param url         用户信息地址，只允许 http/https
     * @param tokenIn     令牌放置方式，缺省 HEADER
     * @param tokenName   请求头/参数名，缺省 Authorization（HEADER）或 token（QUERY）
     * @param tokenPrefix 令牌前缀（如 {@code Bearer }），缺省空
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UserInfoEndpoint(String method, String url, TokenIn tokenIn, String tokenName,
            String tokenPrefix) {

        public String methodOrDefault() {
            return method == null || method.isBlank() ? "GET" : method.trim().toUpperCase(Locale.ROOT);
        }

        public TokenIn tokenInOrDefault() {
            return tokenIn == null ? TokenIn.HEADER : tokenIn;
        }

        public String tokenNameOrDefault() {
            if (tokenName != null && !tokenName.isBlank()) {
                return tokenName.trim();
            }
            return tokenInOrDefault() == TokenIn.HEADER ? "Authorization" : "token";
        }

        public String tokenPrefixOrEmpty() {
            return tokenPrefix == null ? "" : tokenPrefix;
        }
    }

    /**
     * 字段对应（点号路径）。
     *
     * @param subject     账号标识路径，必填（subjectFromInput=true 时可整体省略）
     * @param displayName 显示名路径，可为 null
     * @param email       邮箱路径，可为 null
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FieldMapping(String subject, String displayName, String email) {
    }
}
