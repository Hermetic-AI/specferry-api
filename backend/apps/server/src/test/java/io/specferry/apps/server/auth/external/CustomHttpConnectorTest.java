package io.specferry.apps.server.auth.external;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.specferry.core.policy.AuthenticationFailed;
import io.specferry.core.policy.ExternalIdentity;
import io.specferry.core.policy.ExternalLoginCommand;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 「自定义登录接口」连接器（docs/25 §3.2、§4.5）：对真实的 HTTP 桩覆盖成功（JSON 密码摘要正确性——
 * SHA-256 大写十六进制对固定输入断言）、成功条件不满足、对方 302 不跟随、缺 token 字段、超时。
 */
class CustomHttpConnectorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** docs/25 §3.2：摘要由 SpecFerry 服务端计算——对固定输入断言 SHA-256 大写十六进制。 */
    private static final String SHA256_UPPER_OF_PASSWORD123 =
            "EF92B778BAFE771E89245B89ECBC08A44A4E166C06659911881F383D4473E94F";

    private HttpServer server;

    private int port;

    private final List<String> loginBodies = new CopyOnWriteArrayList<>();

    private final List<String> userInfoTokens = new CopyOnWriteArrayList<>();

    private final AtomicInteger redirectTargetHits = new AtomicInteger();

    @BeforeEach
    void startStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/logon", exchange -> {
            loginBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"code\":\"0\",\"message\":\"OK\",\"data\":{\"token\":\"tok-1\"}}");
        });
        server.createContext("/userInfo", exchange -> {
            userInfoTokens.add(exchange.getRequestHeaders().getFirst("token"));
            respond(exchange, 200,
                    "{\"data\":{\"account\":\"u1001\",\"name\":\"张三\",\"email\":\"zhang@example.com\"}}");
        });
        server.createContext("/fail", exchange ->
                respond(exchange, 200, "{\"code\":\"1001\",\"message\":\"账号或密码错误\"}"));
        // 302 不跟随：跳转目标被命中即失败
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", target("/never-followed"));
            respond(exchange, 302, "");
        });
        server.createContext("/never-followed", exchange -> {
            redirectTargetHits.incrementAndGet();
            respond(exchange, 200, "{\"code\":\"0\"}");
        });
        server.createContext("/no-token", exchange ->
                respond(exchange, 200, "{\"code\":\"0\",\"data\":{\"other\":\"x\"}}"));
        // 登录响应直接带账号标识（无用户信息接口的场景）
        server.createContext("/logon-with-identity", exchange ->
                respond(exchange, 200,
                        "{\"code\":\"0\",\"data\":{\"token\":\"tok-1\",\"account\":\"u1001\",\"name\":\"张三\"}}"));
        server.createContext("/slow", exchange -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 200, "{\"code\":\"0\",\"data\":{\"token\":\"tok-1\"}}");
        });
        server.start();
    }

    @AfterEach
    void stopStub() {
        server.stop(0);
    }

    private String base() {
        return "http://127.0.0.1:" + port;
    }

    private String target(String path) {
        return base() + path;
    }

    private CustomHttpConnector connector(CustomHttpConfig config) {
        return new CustomHttpConnector(config, MAPPER, HttpClient.newHttpClient(), Duration.ofMillis(800));
    }

    /** docs/25 §3.2 的完整配置示例（占位地址换成测试桩）。 */
    private CustomHttpConfig fullConfig(String loginPath) {
        return new CustomHttpConfig(
                new CustomHttpConfig.LoginEndpoint("POST", target(loginPath), "JSON", List.of(
                        new CustomHttpConfig.InputField("account", CustomHttpConfig.ValueFrom.USERNAME, null),
                        new CustomHttpConfig.InputField("password",
                                CustomHttpConfig.ValueFrom.PASSWORD_SHA256_HEX_UPPER, null)),
                        Map.of()),
                new CustomHttpConfig.SuccessCondition("code", "0"),
                new CustomHttpConfig.ErrorField("message"),
                new CustomHttpConfig.TokenField("data.token"),
                new CustomHttpConfig.UserInfoEndpoint("GET", target("/userInfo"),
                        CustomHttpConfig.TokenIn.HEADER, "token", ""),
                new CustomHttpConfig.FieldMapping("data.account", "data.name", "data.email"), null);
    }

    @Test
    void successLoginReadsTokenAndUserInfoWithUppercaseSha256Digest() {
        CustomHttpConnector connector = connector(fullConfig("/logon"));
        ExternalLoginCommand command = new ExternalLoginCommand("corp", "alice", "password123".toCharArray(), null);
        ExternalIdentity identity = connector.verify(command);

        // 字段对应：账号标识、显示名、邮箱来自用户信息接口；签发方固定 provider:<code>
        assertThat(identity.issuer()).isEqualTo("provider:corp");
        assertThat(identity.subject()).isEqualTo("u1001");
        assertThat(identity.displayName()).isEqualTo("张三");
        assertThat(identity.email()).isEqualTo("zhang@example.com");

        // 密码摘要正确性：对方收到的是 64 位大写十六进制 SHA-256，不是明文
        assertThat(loginBodies).hasSize(1);
        JsonNode body = read(loginBodies.get(0));
        assertThat(body.path("account").asText()).isEqualTo("alice");
        assertThat(body.path("password").asText()).isEqualTo(SHA256_UPPER_OF_PASSWORD123);
        // 令牌按配置放进用户信息请求头
        assertThat(userInfoTokens).containsExactly("tok-1");
        // 凭据用完即抹（ExternalLoginCommand 契约）
        assertThat(command.credential()).containsOnly('\0');
    }

    @Test
    void formContentTypeSendsUrlEncodedFields() {
        CustomHttpConfig config = new CustomHttpConfig(
                new CustomHttpConfig.LoginEndpoint("POST", target("/logon"), "FORM", List.of(
                        new CustomHttpConfig.InputField("account", CustomHttpConfig.ValueFrom.USERNAME, null),
                        new CustomHttpConfig.InputField("password",
                                CustomHttpConfig.ValueFrom.PASSWORD_SHA256_HEX_LOWER, null),
                        new CustomHttpConfig.InputField("grant", CustomHttpConfig.ValueFrom.FIXED, "password")),
                        null),
                new CustomHttpConfig.SuccessCondition("code", "0"),
                new CustomHttpConfig.ErrorField("message"),
                new CustomHttpConfig.TokenField("data.token"),
                new CustomHttpConfig.UserInfoEndpoint("GET", target("/userInfo"),
                        CustomHttpConfig.TokenIn.HEADER, "token", ""),
                new CustomHttpConfig.FieldMapping("data.account", "data.name", "data.email"), null);
        connector(config).verify(new ExternalLoginCommand("corp", "alice", "password123".toCharArray(), null));
        assertThat(loginBodies).hasSize(1);
        // 表单格式 + SHA-256 小写 + 固定值字段
        assertThat(loginBodies.get(0)).isEqualTo(
                "account=alice&password=ef92b778bafe771e89245b89ecbc08a44a4e166c06659911881f383d4473e94f"
                        + "&grant=password");
    }

    @Test
    void unmetSuccessConditionIsRejected() {
        CustomHttpConfig config = new CustomHttpConfig(
                new CustomHttpConfig.LoginEndpoint("POST", target("/fail"), "JSON", List.of(
                        new CustomHttpConfig.InputField("account", CustomHttpConfig.ValueFrom.USERNAME, null)),
                        null),
                new CustomHttpConfig.SuccessCondition("code", "0"),
                new CustomHttpConfig.ErrorField("message"),
                null,
                new CustomHttpConfig.UserInfoEndpoint("GET", target("/userInfo"),
                        CustomHttpConfig.TokenIn.HEADER, "token", ""),
                new CustomHttpConfig.FieldMapping("data.account", "data.name", "data.email"), null);
        assertThatThrownBy(() -> connector(config).login("corp", "alice", "x".toCharArray()))
                .isInstanceOfSatisfying(AuthenticationFailed.class,
                        e -> assertThat(e.reasonCode()).isEqualTo("AUTH_EXTERNAL_REJECTED"));
        assertThat(userInfoTokens).isEmpty();
    }

    @Test
    void providerRedirectIsNotFollowed() {
        CustomHttpConfig config = new CustomHttpConfig(
                new CustomHttpConfig.LoginEndpoint("POST", target("/redirect"), "JSON", List.of(
                        new CustomHttpConfig.InputField("account", CustomHttpConfig.ValueFrom.USERNAME, null)),
                        null),
                new CustomHttpConfig.SuccessCondition("code", "0"),
                new CustomHttpConfig.ErrorField("message"),
                new CustomHttpConfig.TokenField("data.token"),
                new CustomHttpConfig.UserInfoEndpoint("GET", target("/userInfo"),
                        CustomHttpConfig.TokenIn.HEADER, "token", ""),
                new CustomHttpConfig.FieldMapping("data.account", "data.name", "data.email"), null);
        assertThatThrownBy(() -> connector(config).login("corp", "alice", "x".toCharArray()))
                .isInstanceOf(AuthenticationFailed.class);
        // 302 原样返回、不跟过去（避免把密码摘要带到第三处，docs/25 §3.2）
        assertThat(redirectTargetHits.get()).isZero();
    }

    @Test
    void missingTokenFieldIsUnavailable() {
        CustomHttpConfig config = new CustomHttpConfig(
                new CustomHttpConfig.LoginEndpoint("POST", target("/no-token"), "JSON", List.of(
                        new CustomHttpConfig.InputField("account", CustomHttpConfig.ValueFrom.USERNAME, null)),
                        null),
                new CustomHttpConfig.SuccessCondition("code", "0"),
                new CustomHttpConfig.ErrorField("message"),
                new CustomHttpConfig.TokenField("data.token"),
                new CustomHttpConfig.UserInfoEndpoint("GET", target("/userInfo"),
                        CustomHttpConfig.TokenIn.HEADER, "token", ""),
                new CustomHttpConfig.FieldMapping("data.account", "data.name", "data.email"), null);
        assertThatThrownBy(() -> connector(config).login("corp", "alice", "x".toCharArray()))
                .isInstanceOfSatisfying(AuthenticationFailed.class,
                        e -> assertThat(e.reasonCode()).isEqualTo("EXTERNAL_UNAVAILABLE"));
        assertThat(userInfoTokens).isEmpty();
    }

    @Test
    void timeoutIsUnavailable() {
        CustomHttpConfig config = new CustomHttpConfig(
                new CustomHttpConfig.LoginEndpoint("POST", target("/slow"), "JSON", List.of(
                        new CustomHttpConfig.InputField("account", CustomHttpConfig.ValueFrom.USERNAME, null)),
                        null),
                new CustomHttpConfig.SuccessCondition("code", "0"),
                new CustomHttpConfig.ErrorField("message"),
                new CustomHttpConfig.TokenField("data.token"),
                new CustomHttpConfig.UserInfoEndpoint("GET", target("/userInfo"),
                        CustomHttpConfig.TokenIn.HEADER, "token", ""),
                new CustomHttpConfig.FieldMapping("data.account", "data.name", "data.email"), null);
        assertThatThrownBy(() -> connector(config).login("corp", "alice", "x".toCharArray()))
                .isInstanceOfSatisfying(AuthenticationFailed.class,
                        e -> assertThat(e.reasonCode()).isEqualTo("EXTERNAL_UNAVAILABLE"));
    }

    /** 点号路径取值（docs/25 §3.2：不引入新的表达式语言）。 */
    @Test
    void dotPathResolution() {
        JsonNode root = read("{\"a\":{\"b\":{\"c\":[1,2]}}}");
        assertThat(CustomHttpConnector.at(root, "a.b.c.1").asInt()).isEqualTo(2);
        assertThat(CustomHttpConnector.at(root, "a.b.missing")).isNull();
        assertThat(CustomHttpConnector.at(root, "")).isNull();
        assertThat(CustomHttpConnector.at(root, null)).isNull();
    }

    /** 对方只回令牌：subjectFromInput=true 时账号标识取登录输入的账号，且不调用户信息接口。 */
    @Test
    void subjectFromInputUsesTypedUsernameWithoutUserInfo() {
        CustomHttpConfig config = new CustomHttpConfig(
                new CustomHttpConfig.LoginEndpoint("POST", target("/logon"), "JSON", List.of(
                        new CustomHttpConfig.InputField("userCode", CustomHttpConfig.ValueFrom.USERNAME, null),
                        new CustomHttpConfig.InputField("password",
                                CustomHttpConfig.ValueFrom.PASSWORD_SHA256_HEX_UPPER, null)),
                        null),
                new CustomHttpConfig.SuccessCondition("code", "0"),
                new CustomHttpConfig.ErrorField("message"),
                new CustomHttpConfig.TokenField("data.token"),
                null,
                null,
                Boolean.TRUE);
        ExternalIdentity identity = connector(config)
                .verify(new ExternalLoginCommand("tms", "014", "password123".toCharArray(), null));
        assertThat(identity.issuer()).isEqualTo("provider:tms");
        assertThat(identity.subject()).isEqualTo("014");
        assertThat(identity.displayName()).isNull();
        // 不再调用户信息接口
        assertThat(userInfoTokens).isEmpty();
    }

    /** 没有用户信息接口时，账号标识直接从登录响应读（mapping.subject 指向登录响应）。 */
    @Test
    void identityComesFromLoginResponseWhenNoUserInfo() {
        CustomHttpConfig config = new CustomHttpConfig(
                new CustomHttpConfig.LoginEndpoint("POST", target("/logon-with-identity"), "JSON", List.of(
                        new CustomHttpConfig.InputField("account", CustomHttpConfig.ValueFrom.USERNAME, null)),
                        null),
                new CustomHttpConfig.SuccessCondition("code", "0"),
                new CustomHttpConfig.ErrorField("message"),
                new CustomHttpConfig.TokenField("data.token"),
                null,
                new CustomHttpConfig.FieldMapping("data.account", "data.name", null),
                null);
        ExternalIdentity identity = connector(config)
                .verify(new ExternalLoginCommand("corp", "alice", "password123".toCharArray(), null));
        assertThat(identity.subject()).isEqualTo("u1001");
        assertThat(identity.displayName()).isEqualTo("张三");
        assertThat(userInfoTokens).isEmpty();
    }

    /** mapping 缺省且未声明 subjectFromInput：配置不合法。 */
    @Test
    void mappingIsRequiredUnlessSubjectFromInput() {
        assertThatThrownBy(() -> new CustomHttpConfig(
                new CustomHttpConfig.LoginEndpoint("POST", target("/logon"), "JSON", List.of(
                        new CustomHttpConfig.InputField("account", CustomHttpConfig.ValueFrom.USERNAME, null)),
                        null),
                new CustomHttpConfig.SuccessCondition("code", "0"),
                new CustomHttpConfig.ErrorField("message"),
                null, null, null, null))
                .isInstanceOf(NullPointerException.class);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
        exchange.close();
    }

    /** readTree 的免检包装（桩数据固定，IOException 视为测试错误）。 */
    private static JsonNode read(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
