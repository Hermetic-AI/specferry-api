package io.specferry.apps.server.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.specferry.apps.server.admin.AdminTool;
import io.specferry.apps.server.auth.AuthController;
import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.io.OutputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 第三方登录端到端（docs/25 §4.4、§8 验证清单）：管理员创建「自定义登录接口」登录方式 → 第一次登录
 * 自动建号（状态正常、无本地密码、无个人空间、按默认设置加入空间并授予两字段角色、审计
 * user.auto_provision 与 auth.login）→ 第二次登录不重复建号且同步显示名 → /meta 出现入口 → 停用后
 * 401 → 有绑定账号时删除 409。走真实 MySQL（Flyway 到 V16）与 JDK HttpServer 桩。
 *
 * <p>需要真实 MySQL 时设置环境变量 {@code SF_IT_MYSQL_URL}（可选 {@code SF_IT_MYSQL_USER} /
 * {@code SF_IT_MYSQL_PASSWORD}）；未设置时整类跳过，默认构建不依赖数据库。
 */
@EnabledIfEnvironmentVariable(named = LoginProviderProvisionIt.ENV_URL, matches = ".+")
@SpringBootTest(properties = "specferry.auth.min-password-length=3")
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.context.TestPropertySource(properties = "specferry.auth.legacy-bootstrap=true")
class LoginProviderProvisionIt {

    static final String ENV_URL = "SF_IT_MYSQL_URL";
    private static final String ENV_USER = "SF_IT_MYSQL_USER";
    private static final String ENV_PASSWORD = "SF_IT_MYSQL_PASSWORD";

    private static final String CSRF_COOKIE = "XSRF-TOKEN";
    private static final String CSRF_HEADER = "X-XSRF-TOKEN";

    private static final String BOOTSTRAP_CODE_PATTERN = "[A-Za-z0-9]{32}";
    private static final String ADMIN_PASSWORD = "bootstrap-admin-3";
    private static final String ADMIN_USERNAME = "admin-" + UUID.randomUUID().toString().substring(0, 8);
    private static final String PROVIDER_CODE = "itprov";
    /** 对固定输入断言 SHA-256 大写十六进制摘要（docs/25 §8）。 */
    private static final String SHA256_UPPER_OF_PASSWORD123 =
            "EF92B778BAFE771E89245B89ECBC08A44A4E166C06659911881F383D4473E94F";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 用例间共享的生命周期状态（按 @Order 串联）。 */
    private static String adminCsrf;
    private static MockHttpSession adminSession;
    private static String providerId;
    private static HttpServer stub;
    private static int stubPort;
    private static final List<String> LOGIN_BODIES = new CopyOnWriteArrayList<>();
    /** 对方返回的显示名：第二段用例改成「张三改」验证资料同步。 */
    private static volatile String stubDisplayName = "张三";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",
                () -> env(ENV_URL, "jdbc:mysql://127.0.0.1:3306/none?connectTimeout=1000"));
        registry.add("spring.datasource.username", () -> env(ENV_USER, "none"));
        registry.add("spring.datasource.password", () -> env(ENV_PASSWORD, "none"));
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @Test
    @Order(1)
    void bootstrapAdminAndStartStub() throws Exception {
        wipeAuthData();
        stubDisplayName = "张三";
        startStub();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int exit = new AdminTool().run(new String[] {"bootstrap"},
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8), adminToolEnv());
        assertThat(exit).isZero();
        Matcher matcher = Pattern.compile(BOOTSTRAP_CODE_PATTERN).matcher(out.toString(StandardCharsets.UTF_8));
        assertThat(matcher.find()).isTrue();
        String code = matcher.group();

        MvcResult login = mvc.perform(post(AuthController.PATH_BOOTSTRAP)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + code + "\",\"username\":\"" + ADMIN_USERNAME + "\","
                                + "\"password\":\"" + ADMIN_PASSWORD + "\",\"displayName\":\"实例管理员\"}"))
                .andExpect(status().isOk())
                .andReturn();
        adminSession = (MockHttpSession) login.getRequest().getSession(false);
        assertThat(adminSession).isNotNull();
        adminCsrf = login.getResponse().getCookie(CSRF_COOKIE).getValue();
    }

    @Test
    @Order(2)
    void createProviderViaAdminApi() throws Exception {
        String config = MAPPER.writeValueAsString(Map.of(
                "login", Map.of(
                        "method", "POST",
                        "url", target("/logon"),
                        "contentType", "JSON",
                        "fields", List.of(
                                Map.of("name", "account", "from", "USERNAME"),
                                Map.of("name", "password", "from", "PASSWORD_SHA256_HEX_UPPER")),
                        "headers", Map.of()),
                "success", Map.of("path", "code", "equals", "0"),
                "errorMessage", Map.of("path", "message"),
                "token", Map.of("path", "data.token"),
                "userInfo", Map.of(
                        "method", "GET",
                        "url", target("/userInfo"),
                        "tokenIn", "HEADER", "tokenName", "token", "tokenPrefix", ""),
                "mapping", Map.of("subject", "data.account", "displayName", "data.name", "email", "data.email")));
        String provision = MAPPER.writeValueAsString(Map.of(
                "autoCreate", true, "syncProfile", true));

        MvcResult created = mvc.perform(post("/api/v1/admin/login-providers")
                        .session(adminSession)
                        .cookie(new jakarta.servlet.http.Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + PROVIDER_CODE + "\",\"kind\":\"CUSTOM_HTTP\","
                                + "\"displayName\":\"IT 企业账号\",\"enabled\":true,"
                                + "\"config\":" + config + ",\"provision\":" + provision + "}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value(PROVIDER_CODE))
                .andExpect(jsonPath("$.secretSet").value(false))
                .andExpect(jsonPath("$.managedBy").value("PAGE"))
                .andExpect(jsonPath("$.users").value(0))
                .andReturn();
        providerId = MAPPER.readTree(created.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("id").asText();

        // 列表不回 secret（docs/25 §8）
        String list = mvc.perform(get("/api/v1/admin/login-providers").session(adminSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].secretSet").value(false))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(list).doesNotContain("secretEnc").doesNotContain("\"secret\":");
    }

    @Test
    @Order(3)
    void firstExternalLoginAutoProvisionsAccount() throws Exception {
        // /meta 匿名可见入口（docs/25 §4.3）
        mvc.perform(get("/api/v1/meta"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.loginProviders[0].code").value(PROVIDER_CODE))
                .andExpect(jsonPath("$.loginProviders[0].kind").value("CUSTOM_HTTP"));

        MvcResult login = mvc.perform(post("/api/v1/auth/providers/" + PROVIDER_CODE + "/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"u1001\",\"password\":\"password123\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("u1001"))
                .andExpect(jsonPath("$.displayName").value("张三"))
                .andReturn();
        String userId = MAPPER.readTree(login.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("userId").asText();
        assertThat(userId).isNotBlank();

        // 对方收到的是 64 位大写十六进制 SHA-256，不是明文（docs/25 §8）
        assertThat(LOGIN_BODIES).hasSize(1);
        assertThat(MAPPER.readTree(LOGIN_BODIES.get(0)).path("password").asText())
                .isEqualTo(SHA256_UPPER_OF_PASSWORD123);

        // 自动建号：状态正常、有 provider 身份、没有本地密码
        assertThat(jdbc.queryForObject(
                "SELECT state FROM " + AuthSchema.TABLE_USER_ACCOUNT + " WHERE id = ?",
                String.class, ObjectId.of(userId).toBytes())).isEqualTo(AuthSchema.STATE_ACTIVE);
        assertThat(jdbc.queryForObject(
                "SELECT password_hash FROM " + AuthSchema.TABLE_IDENTITY + " WHERE issuer = ? AND subject = ?",
                Object.class, "provider:" + PROVIDER_CODE, "u1001")).isNull();
        // 不建个人空间（docs/25 §3.4）：本用例 provision 未配 joinSpace，也没有 personal- 空间
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + AuthSchema.TABLE_WORKSPACE + " WHERE slug LIKE 'personal-%'",
                Long.class)).isZero();
        // 审计：user.auto_provision 与 auth.login（docs/25 §4.6）
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + AuthSchema.TABLE_AUDIT_EVENT
                        + " WHERE action = 'user.auto_provision' AND reason_code = 'USER_AUTO_PROVISIONED'"
                        + " AND actor_id = ?", Long.class, ObjectId.of(userId).toBytes())).isEqualTo(1L);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + AuthSchema.TABLE_AUDIT_EVENT
                        + " WHERE action = 'auth.login' AND decision = 'ALLOW' AND actor_id = ?",
                Long.class, ObjectId.of(userId).toBytes())).isGreaterThanOrEqualTo(1L);
    }

    @Test
    @Order(4)
    void secondLoginReusesAccountAndSyncsProfile() throws Exception {
        stubDisplayName = "张三改";
        MvcResult login = mvc.perform(post("/api/v1/auth/providers/" + PROVIDER_CODE + "/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"u1001\",\"password\":\"password123\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").value("张三改"))
                .andReturn();
        String userId = MAPPER.readTree(login.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("userId").asText();

        // 第二次登录不重复建号（docs/25 §8）
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + AuthSchema.TABLE_IDENTITY
                        + " WHERE issuer = ? AND subject = ?",
                Long.class, "provider:" + PROVIDER_CODE, "u1001")).isEqualTo(1L);
        // 对方改了显示名，开启同步后下次登录跟着改（docs/25 §8）
        assertThat(jdbc.queryForObject(
                "SELECT display_name FROM " + AuthSchema.TABLE_USER_ACCOUNT + " WHERE id = ?",
                String.class, ObjectId.of(userId).toBytes())).isEqualTo("张三改");
    }

    @Test
    @Order(5)
    void disablingProviderRejectsLoginAndDeleteIs409() throws Exception {
        mvc.perform(put("/api/v1/admin/login-providers/" + providerId + "/state")
                        .session(adminSession)
                        .cookie(new jakarta.servlet.http.Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk());
        // 停用后不能再这样登录（docs/25 §8）
        mvc.perform(post("/api/v1/auth/providers/" + PROVIDER_CODE + "/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"u1001\",\"password\":\"password123\"}"))
                .andExpect(status().isUnauthorized());

        // 已有账号用这种方式登录过：删除 409，只能停用（docs/25 §4.3）
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .delete("/api/v1/admin/login-providers/" + providerId)
                        .session(adminSession)
                        .cookie(new jakarta.servlet.http.Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.LOGIN_PROVIDER_CONFLICT));
    }

    // ------------------------------------------------------------------
    // 测试辅助
    // ------------------------------------------------------------------

    private static Map<String, String> adminToolEnv() {
        return Map.of(
                "SPECFERRY_DB_URL", requireEnv(ENV_URL),
                "SPRING_DATASOURCE_USERNAME", requireEnv(ENV_USER),
                "SPRING_DATASOURCE_PASSWORD", requireEnv(ENV_PASSWORD));
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少环境变量 " + name + "（集成测试需要真实 MySQL 连接）");
        }
        return value;
    }

    /** 清空鉴权域数据（V16 的 login_provider 一并清理），保证 IT 可重复执行。 */
    private void wipeAuthData() {
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_AUDIT_EVENT);
        jdbc.execute("DELETE FROM login_provider");
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_ROLE_BINDING);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_ROLE_ACTION);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_ROLE);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_WORKSPACE_MEMBER);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_PROJECT);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_IDENTITY);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_USER_ACCOUNT);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_WORKSPACE);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_INSTANCE_BOOTSTRAP);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_INSTANCE_ADMIN);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_INSTANCE_SETTING);
    }

    private static void startStub() throws IOException {
        stub = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stubPort = stub.getAddress().getPort();
        stub.createContext("/logon", exchange -> {
            LOGIN_BODIES.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, "{\"code\":\"0\",\"data\":{\"token\":\"tok-it\"}}");
        });
        stub.createContext("/userInfo", exchange -> respond(exchange,
                "{\"data\":{\"account\":\"u1001\",\"name\":\"" + stubDisplayName
                        + "\",\"email\":\"zhang@example.com\"}}"));
        stub.start();
    }

    private static String target(String path) {
        return "http://127.0.0.1:" + stubPort + path;
    }

    private static void respond(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        exchange.close();
    }
}
