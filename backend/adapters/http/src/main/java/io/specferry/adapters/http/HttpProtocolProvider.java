package io.specferry.adapters.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.runner.ExecutionPorts;
import io.specferry.core.runner.ProtocolProvider;
import io.specferry.core.runner.RunHandle;
import io.specferry.core.runner.RunLimits;
import io.specferry.core.runner.RunPlan;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okio.BufferedSink;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * HTTP 协议提供方（docs/02 §2「执行内核」、§2.2「HTTP、WebSocket、SSE」）。
 *
 * <p>调试器是协议客户端：本类只负责把已冻结的请求模板装配为一次真实的 HTTP 调用，并把全过程
 * 拆成 {@code resolved → headers → body.chunk → terminal} 的事件流（见 {@link HttpRunHandle}）。
 * 协议声明能力、不自行获取网络权限；超时与取消一律来自 {@link RunLimits} 与 {@link ExecutionPorts}。
 *
 * <h2>请求模板约定（RunPlan.protocolConfig）</h2>
 *
 * <p>服务端与 Agent 按下列结构组装 protocolConfig；本适配器只按约定解析，不做变量插值：
 *
 * <pre>{@code
 * {
 *   "request": {
 *     "method": "POST",                            // 必填，合法 HTTP token，大小写敏感
 *     "url": "https://api.example.com/orders",     // 必填，仅支持 http/https
 *     "headers": [                                 // 可选数组，同名头可重复出现
 *       {"name": "Content-Type", "value": "application/json", "enabled": true}
 *     ],
 *     "query": [ {"name": "page", "value": "1"} ], // 可选数组，支持重复查询键（docs/02 §2.2）
 *     "body": "文本正文"                            // 可选：字符串按 UTF-8 编码；或对象 {"base64": "..."}
 *   },
 *   "followRedirects": false                       // 可选，默认 false（调试器默认不跟随重定向）
 * }
 * }</pre>
 *
 * <p>头的 {@code enabled} 缺省为 {@code true}，为 {@code false} 时整条头不发送。
 * 头名必须是合法 token；头值包含 CR/LF 直接抛 {@link IllegalArgumentException}
 * （docs/02 §2.1「拒绝换行注入」），其余控制字符交由 OkHttp 校验。
 *
 * <p>{@link RunPlan#inputSnapshot()} 本适配器暂不使用：变量插值（{@code {{var}}}、{@code {{secret:...}}}
 * 等动态函数）属 Agent 本机职责，进入本类前应已完成求值、编码与目标校验（docs/02 §2.1）。
 *
 * <h2>限额映射（RunLimits → OkHttp）</h2>
 *
 * <ul>
 *   <li>{@code connectTimeout} → 连接超时（docs/02：默认 10 秒）；</li>
 *   <li>{@code streamIdleTimeout} → 读空闲超时（docs/02：流独立设置空闲超时）；</li>
 *   <li>{@code requestTimeout} → 整次调用超时（docs/02：普通请求 60 秒），由
 *       {@link HttpRunHandle} 内部调度取消实现——OkHttp 的 callTimeout 以「取消调用」实现超时，
 *       无法与显式取消区分终态。</li>
 * </ul>
 *
 * <p>followRedirects 默认关闭：重定向后的真实目标会绕过 resolved 事件的地址呈现，
 * 需要跟随重定向时由模板显式开启。
 */
public class HttpProtocolProvider implements ProtocolProvider {

    /** 协议 ID：与 IR 的 protocol 判别字段对应（docs/02 §2）。 */
    public static final String PROTOCOL_ID = "http";

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String FIELD_REQUEST = "request";
    private static final String FIELD_METHOD = "method";
    private static final String FIELD_URL = "url";
    private static final String FIELD_HEADERS = "headers";
    private static final String FIELD_NAME = "name";
    private static final String FIELD_VALUE = "value";
    private static final String FIELD_ENABLED = "enabled";
    private static final String FIELD_QUERY = "query";
    private static final String FIELD_BODY = "body";
    private static final String FIELD_BASE64 = "base64";
    private static final String FIELD_FOLLOW_REDIRECTS = "followRedirects";

    private static final String SCHEME_HTTP = "http";
    private static final String SCHEME_HTTPS = "https";

    private static final String CAPABILITY_HTTP_1_1 = "http/1.1";
    private static final String CAPABILITY_HTTP_2 = "http/2";
    private static final String CAPABILITY_STREAMING = "streaming";

    /** RFC 7230 的 token 规则：方法名与请求头名都必须匹配（docs/02 §2.1「拒绝换行注入」）。 */
    private static final Pattern TOKEN_PATTERN = Pattern.compile("[!#$%&'*+\\-.^_`|~0-9A-Za-z]+");

    /** OkHttp 不允许这些方法携带请求体，模板中给出 body 时直接拒绝。 */
    private static final Set<String> BODYLESS_METHODS = Set.of("GET", "HEAD", "TRACE", "CONNECT", "OPTIONS");

    /** OkHttp 要求这些方法必须显式携带（可为空的）请求体。 */
    private static final Set<String> BODY_REQUIRED_METHODS = Set.of("POST", "PUT", "PATCH");

    @Override
    public String id() {
        return PROTOCOL_ID;
    }

    @Override
    public Set<String> capabilities() {
        return Set.of(CAPABILITY_HTTP_1_1, CAPABILITY_HTTP_2, CAPABILITY_STREAMING);
    }

    /**
     * 校验请求模板并创建运行句柄。
     *
     * <p>模板非法时抛 {@link IllegalArgumentException}；此阶段只做校验与装配，不产生网络 I/O，
     * 真正的调用由 {@link HttpRunHandle} 首次订阅事件流时触发。
     */
    @Override
    public RunHandle start(RunPlan immutablePlan, ExecutionPorts ports) {
        Objects.requireNonNull(immutablePlan, "immutablePlan must not be null");
        Objects.requireNonNull(ports, "ports must not be null");
        RequestSpec spec = parseRequestSpec(immutablePlan.protocolConfig());
        OkHttpClient client = newClient(immutablePlan.limits(), spec.followRedirects());
        return new HttpRunHandle(immutablePlan, ports, client.newCall(buildRequest(spec)));
    }

    private RequestSpec parseRequestSpec(ObjectNode protocolConfig) {
        JsonNode request = protocolConfig.get(FIELD_REQUEST);
        if (request == null || !request.isObject()) {
            throw new IllegalArgumentException("protocolConfig.request 缺失或不是对象");
        }
        String method = request.path(FIELD_METHOD).asText("");
        if (!TOKEN_PATTERN.matcher(method).matches()) {
            throw new IllegalArgumentException("request.method 缺失或不是合法的 HTTP 方法: " + method);
        }
        String url = request.path(FIELD_URL).asText("");
        if (url.isBlank()) {
            throw new IllegalArgumentException("request.url 缺失或为空");
        }
        return new RequestSpec(method, parseUrl(url), parseHeaders(request), parseQuery(request),
                parseBody(request), protocolConfig.path(FIELD_FOLLOW_REDIRECTS).asBoolean(false));
    }

    private HttpUrl parseUrl(String url) {
        HttpUrl parsed;
        try {
            parsed = HttpUrl.get(url);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("request.url 无法解析: " + url, e);
        }
        if (!SCHEME_HTTP.equals(parsed.scheme()) && !SCHEME_HTTPS.equals(parsed.scheme())) {
            throw new IllegalArgumentException("request.url 仅支持 http/https: " + url);
        }
        return parsed;
    }

    private List<HeaderEntry> parseHeaders(JsonNode request) {
        List<HeaderEntry> headers = new ArrayList<>();
        JsonNode array = request.get(FIELD_HEADERS);
        if (array == null || array.isNull()) {
            return headers;
        }
        if (!array.isArray()) {
            throw new IllegalArgumentException("request.headers 必须是数组");
        }
        for (JsonNode item : array) {
            if (!item.path(FIELD_ENABLED).asBoolean(true)) {
                continue;
            }
            String name = item.path(FIELD_NAME).asText("");
            String value = item.path(FIELD_VALUE).asText("");
            validateHeader(name, value);
            headers.add(new HeaderEntry(name, value));
        }
        return headers;
    }

    private void validateHeader(String name, String value) {
        if (!TOKEN_PATTERN.matcher(name).matches()) {
            throw new IllegalArgumentException("请求头 name 缺失或不是合法 token: " + name);
        }
        if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("请求头 value 不得包含 CR/LF（防换行注入）: " + name);
        }
    }

    private List<QueryEntry> parseQuery(JsonNode request) {
        List<QueryEntry> query = new ArrayList<>();
        JsonNode array = request.get(FIELD_QUERY);
        if (array == null || array.isNull()) {
            return query;
        }
        if (!array.isArray()) {
            throw new IllegalArgumentException("request.query 必须是数组");
        }
        for (JsonNode item : array) {
            String name = item.path(FIELD_NAME).asText("");
            if (name.isEmpty()) {
                throw new IllegalArgumentException("request.query 的 name 缺失或为空");
            }
            query.add(new QueryEntry(name, item.path(FIELD_VALUE).asText("")));
        }
        return query;
    }

    private byte[] parseBody(JsonNode request) {
        JsonNode body = request.get(FIELD_BODY);
        if (body == null || body.isNull()) {
            return null;
        }
        if (body.isTextual()) {
            return body.asText().getBytes(StandardCharsets.UTF_8);
        }
        if (body.isObject()) {
            JsonNode base64 = body.get(FIELD_BASE64);
            if (base64 == null || !base64.isTextual()) {
                throw new IllegalArgumentException("request.body 对象形式必须包含 base64 字段");
            }
            try {
                return Base64.getDecoder().decode(base64.asText());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("request.body.base64 不是合法的 Base64 编码", e);
            }
        }
        throw new IllegalArgumentException("request.body 必须是字符串或 {base64:...} 对象");
    }

    private Request buildRequest(RequestSpec spec) {
        HttpUrl.Builder urlBuilder = spec.url().newBuilder();
        for (QueryEntry entry : spec.query()) {
            urlBuilder.addQueryParameter(entry.name(), entry.value());
        }
        Request.Builder builder = new Request.Builder().url(urlBuilder.build());
        for (HeaderEntry entry : spec.headers()) {
            builder.addHeader(entry.name(), entry.value());
        }
        return builder.method(spec.method(), resolveRequestBody(spec.method(), spec.body())).build();
    }

    private RequestBody resolveRequestBody(String method, byte[] bodyBytes) {
        if (bodyBytes != null) {
            if (BODYLESS_METHODS.contains(method)) {
                throw new IllegalArgumentException("method " + method + " 不支持携带请求体");
            }
            return requestBodyOf(bodyBytes);
        }
        if (BODY_REQUIRED_METHODS.contains(method)) {
            return requestBodyOf(new byte[0]);
        }
        return null;
    }

    /**
     * 以匿名实现构造定长请求体：Content-Type 不在此推断，统一由模板的 {@code Content-Type} 头给定，
     * 交给 OkHttp 的桥接拦截器补充。
     */
    private static RequestBody requestBodyOf(byte[] bytes) {
        return new RequestBody() {
            @Override
            public MediaType contentType() {
                return null;
            }

            @Override
            public long contentLength() {
                return bytes.length;
            }

            @Override
            public void writeTo(BufferedSink sink) throws IOException {
                sink.write(bytes);
            }
        };
    }

    private OkHttpClient newClient(RunLimits limits, boolean followRedirects) {
        return new OkHttpClient.Builder()
                .connectTimeout(limits.connectTimeout())
                .readTimeout(limits.streamIdleTimeout())
                .followRedirects(followRedirects)
                .followSslRedirects(followRedirects)
                .build();
    }

    /** 解析并校验后的请求模板。 */
    private record RequestSpec(String method, HttpUrl url, List<HeaderEntry> headers,
                               List<QueryEntry> query, byte[] body, boolean followRedirects) {
    }

    private record HeaderEntry(String name, String value) {
    }

    private record QueryEntry(String name, String value) {
    }
}
