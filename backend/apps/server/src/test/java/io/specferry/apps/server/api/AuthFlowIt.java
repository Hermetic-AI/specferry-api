package io.specferry.apps.server.api;

import io.specferry.apps.server.admin.AdminTool;
import io.specferry.apps.server.auth.AuthController;
import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Action;
import io.specferry.core.policy.IdentityProvider;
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
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import jakarta.servlet.http.Cookie;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 权限体系端到端（docs/04 §1–§3）：AdminTool 生成一次性引导码 → 引导码兑换（创建实例管理员、
 * 默认空间与内置角色）→ 登录（Argon2id + 失败审计）→ me → 经 RBAC 提交变更 → 只读用户越权 403
 * 与拒绝审计 → 登出后旧会话失效 → 重复兑换 409。走真实 MySQL（Flyway V1–V3）。
 *
 * <p>需要真实 MySQL 时设置环境变量 {@code SF_IT_MYSQL_URL}（可选 {@code SF_IT_MYSQL_USER} /
 * {@code SF_IT_MYSQL_PASSWORD}）；未设置时整类跳过，默认构建不依赖数据库。用例按 {@code @Order}
 * 串联生命周期，运行前清空鉴权域数据以保证可重复执行。
 */
@EnabledIfEnvironmentVariable(named = AuthFlowIt.ENV_URL, matches = ".+")
@SpringBootTest
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.context.TestPropertySource(properties = "specferry.auth.legacy-bootstrap=true")
class AuthFlowIt {

    static final String ENV_URL = "SF_IT_MYSQL_URL";
    private static final String ENV_USER = "SF_IT_MYSQL_USER";
    private static final String ENV_PASSWORD = "SF_IT_MYSQL_PASSWORD";

    private static final String CSRF_COOKIE = "XSRF-TOKEN";
    private static final String CSRF_HEADER = "X-XSRF-TOKEN";

    private static final String ADMIN_PASSWORD = "bootstrap-admin-12";
    private static final String READONLY_PASSWORD = "readonly-user-123";
    private static final String BOOTSTRAP_CODE_PATTERN = "[A-Za-z0-9]{32}";

    private static final String ADMIN_USERNAME = "admin-" + UUID.randomUUID().toString().substring(0, 8);
    private static final String READONLY_USERNAME = "reader-" + UUID.randomUUID().toString().substring(0, 8);

    private static final UUID READONLY_USER_ID = UUID.fromString("2a3b4c5d-0004-4b04-8b04-000000000004");
    private static final UUID READONLY_ROLE_ID = UUID.fromString("2a3b4c5d-0005-4b05-8b05-000000000005");

    /** 用例间共享的生命周期状态（按 @Order 串联）。 */
    private static String bootstrapCode;
    private static ObjectId adminUserId;
    private static MockHttpSession adminSession;
    private static String adminCsrf;
    private static ObjectId projectId;
    private static ObjectId readonlyUserId;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PasswordEncoder passwordEncoder;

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
    // 生命周期：docs/04 §1 引导 → §3 登录/会话 → §2 授权与审计
    // ------------------------------------------------------------------

    @Test
    @Order(1)
    void bootstrapCodeIsIssuedOnceAndRedeemedOnce() throws Exception {
        wipeAuthData();

        // AdminTool 生成一次性引导码（自带 JDBC，不经 Spring）
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit = new AdminTool().run(new String[] {"bootstrap"},
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), adminToolEnv());
        assertThat(exit).isZero();
        String output = out.toString(StandardCharsets.UTF_8);
        Matcher matcher = Pattern.compile(BOOTSTRAP_CODE_PATTERN).matcher(output);
        assertThat(matcher.find()).as("引导码应打印到 stdout：%s", output).isTrue();
        bootstrapCode = matcher.group();
        assertThat(err.toString(StandardCharsets.UTF_8)).doesNotContain(bootstrapCode);

        // 兑换：创建实例管理员 + 默认空间 + 内置角色（docs/04 §1）
        MvcResult result = mvc.perform(post(AuthController.PATH_BOOTSTRAP)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bootstrapBody(bootstrapCode, ADMIN_USERNAME, ADMIN_PASSWORD, "实例管理员")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value(ADMIN_USERNAME))
                .andExpect(jsonPath("$.displayName").value("实例管理员"))
                .andExpect(jsonPath("$.userId").isNotEmpty())
                .andReturn();
        adminUserId = ObjectId.of(jsonPathValue(result, "$.userId"));

        // 已有实例管理员：同一引导码再次兑换 → 409（docs/04 §1）
        mvc.perform(post(AuthController.PATH_BOOTSTRAP)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bootstrapBody(bootstrapCode, "another", ADMIN_PASSWORD, "再来一次")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.BOOTSTRAP_ALREADY_DONE));

        // 已有实例管理员：AdminTool 拒绝再次签发（退出码 3）
        ByteArrayOutputStream errAgain = new ByteArrayOutputStream();
        int exitAgain = new AdminTool().run(new String[] {"bootstrap"},
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(errAgain, true, StandardCharsets.UTF_8), adminToolEnv());
        assertThat(exitAgain).isEqualTo(3);
        assertThat(errAgain.toString(StandardCharsets.UTF_8)).contains("已有实例管理员");

        // 引导码兑换审计已落库（docs/04 §3）
        assertThat(countAudit(AuthSchema.ACTION_AUTH_BOOTSTRAP, "ALLOW", null, adminUserId)).isEqualTo(1L);
    }

    @Test
    @Order(2)
    void loginWritesSessionAndAuditsFailures() throws Exception {
        // 凭据错误 → 401 统一错误体（docs/04 §3：对外不区分原因）
        mvc.perform(post(AuthController.PATH_LOGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody(ADMIN_USERNAME, "wrong-password-1")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED));

        // 正确凭据 → 200 并建立会话
        MvcResult login = mvc.perform(post(AuthController.PATH_LOGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody(ADMIN_USERNAME, ADMIN_PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value(ADMIN_USERNAME))
                .andExpect(cookie().exists(CSRF_COOKIE))
                .andReturn();
        adminSession = (MockHttpSession) login.getRequest().getSession(false);
        assertThat(adminSession).as("登录成功应创建 HttpSession").isNotNull();
        adminCsrf = login.getResponse().getCookie(CSRF_COOKIE).getValue();

        // me：会话内返回当前用户（docs/04 §3）
        mvc.perform(get(AuthController.PATH_ME).session(adminSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(adminUserId.value()))
                .andExpect(jsonPath("$.username").value(ADMIN_USERNAME))
                .andExpect(jsonPath("$.displayName").value("实例管理员"));

        // 审计：失败（已知主体）与成功都落 audit_event（docs/04 §3）
        assertThat(countAudit(AuthSchema.ACTION_AUTH_LOGIN, "DENY", "AUTH_BAD_PASSWORD", adminUserId))
                .isEqualTo(1L);
        assertThat(countAudit(AuthSchema.ACTION_AUTH_LOGIN, "ALLOW", null, adminUserId)).isEqualTo(1L);
    }

    @Test
    @Order(3)
    void contractWriteIsAllowedForInstanceAdmin() throws Exception {
        ObjectId workspaceId = defaultWorkspaceId();
        projectId = ObjectId.newId();
        seedProject(projectId, workspaceId, adminUserId);

        mvc.perform(post(ChangeController.PATH, projectId.value(), ObjectId.newId().value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(upsertBody(0, ObjectId.newId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1));
    }

    @Test
    @Order(4)
    void readonlyUserIsDeniedWithAudit() throws Exception {
        ObjectId workspaceId = defaultWorkspaceId();
        readonlyUserId = ObjectId.of(READONLY_USER_ID.toString());
        seedReadonlyUser(workspaceId);

        // 只读用户登录成功（docs/04 §3：本地身份 Argon2id）
        MvcResult login = mvc.perform(post(AuthController.PATH_LOGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody(READONLY_USERNAME, READONLY_PASSWORD)))
                .andExpect(status().isOk())
                .andReturn();
        MockHttpSession readonlySession = (MockHttpSession) login.getRequest().getSession(false);
        String readonlyCsrf = login.getResponse().getCookie(CSRF_COOKIE).getValue();

        // 缺 contract.write → 403（docs/04 §2.2：无动作权限返回 403）
        mvc.perform(post(ChangeController.PATH, projectId.value(), ObjectId.newId().value())
                        .session(readonlySession)
                        .cookie(new Cookie(CSRF_COOKIE, readonlyCsrf))
                        .header(CSRF_HEADER, readonlyCsrf)
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(upsertBody(0, ObjectId.newId())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ApiError.FORBIDDEN));

        // RBAC 拒绝审计：action=被拒动作（docs/04 §3）
        assertThat(countAudit(Action.CONTRACT_WRITE.code(), "DENY", "DEFAULT_DENY", readonlyUserId))
                .isEqualTo(1L);
    }

    @Test
    @Order(5)
    void profileIsSavedForCurrentAccountOnly() throws Exception {
        // 资料更新仅作用于会话本人，旧标签页提交其他账号的资料时拒绝写入。
        String profile = """
                {"expectedUserId":"%s","displayName":"小舟","email":"zhou@example.com","avatar":"blue"}
                """;
        mvc.perform(put(AuthController.PATH_PROFILE).session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf)).header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON).content(profile.formatted(readonlyUserId.value())))
                .andExpect(status().isUnauthorized());
        mvc.perform(put(AuthController.PATH_PROFILE).session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf)).header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON).content(profile.formatted(adminUserId.value())))
                .andExpect(status().isOk());
        mvc.perform(get(AuthController.PATH_ME).session(adminSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value(ADMIN_USERNAME))
                .andExpect(jsonPath("$.displayName").value("小舟"))
                .andExpect(jsonPath("$.email").value("zhou@example.com"))
                .andExpect(jsonPath("$.avatar").value("blue"));
        assertThat(jdbc.queryForObject("SELECT display_name FROM user_account WHERE id = ?",
                String.class, readonlyUserId.toBytes())).isEqualTo(READONLY_USERNAME);
    }

    @Test
    @Order(6)
    void logoutInvalidatesOldSession() throws Exception {
        mvc.perform(post(AuthController.PATH_LOGOUT)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk());

        // 旧会话已失效：同一 Cookie 再访问 me → 401（docs/04 §3）
        mvc.perform(get(AuthController.PATH_ME).session(adminSession))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED));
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

    /** 清空鉴权域数据，保证 IT 可重复执行；版本存储表（V1/V2）不受影响。 */
    private void wipeAuthData() {
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_AUDIT_EVENT);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_ROLE_BINDING);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_ROLE_ACTION);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_ROLE);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_WORKSPACE_MEMBER);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_PROJECT);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_IDENTITY);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_USER_ACCOUNT);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_WORKSPACE);
        jdbc.execute("DELETE FROM " + AuthSchema.TABLE_INSTANCE_BOOTSTRAP);
    }

    private ObjectId defaultWorkspaceId() {
        String id = jdbc.queryForObject(
                "SELECT LOWER(HEX(id)) FROM " + AuthSchema.TABLE_WORKSPACE + " WHERE slug = ?",
                String.class, AuthSchema.DEFAULT_WORKSPACE_SLUG);
        return ObjectId.of(id.replaceAll("(\\w{8})(\\w{4})(\\w{4})(\\w{4})(\\w{12})", "$1-$2-$3-$4-$5"));
    }

    private void seedProject(ObjectId projectId, ObjectId workspaceId, ObjectId ownerId) {
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_PROJECT + "(id, workspace_id, slug, state, owner_id)"
                        + " VALUES (?, ?, ?, ?, ?)",
                projectId.toBytes(), workspaceId.toBytes(), "it-auth-" + UUID.randomUUID().toString().substring(0, 8),
                AuthSchema.STATE_ACTIVE, ownerId.toBytes());
    }

    /** 第二用户：只读角色（仅 contract.read），用于验证越权拒绝（docs/04 §2.1 只读访客）。 */
    private void seedReadonlyUser(ObjectId workspaceId) {
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_USER_ACCOUNT + "(id, display_name, state, created_at)"
                        + " VALUES (?, ?, ?, ?)",
                uuidBytes(READONLY_USER_ID), READONLY_USERNAME, AuthSchema.STATE_ACTIVE,
                LocalDateTime.now(ZoneOffset.UTC));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_IDENTITY + "(user_id, issuer, subject, password_hash)"
                        + " VALUES (?, ?, ?, ?)",
                uuidBytes(READONLY_USER_ID), IdentityProvider.LOCAL_ISSUER, READONLY_USERNAME,
                passwordEncoder.encode(READONLY_PASSWORD));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_WORKSPACE_MEMBER + "(workspace_id, user_id, state, joined_at)"
                        + " VALUES (?, ?, ?, ?)",
                workspaceId.toBytes(), uuidBytes(READONLY_USER_ID), AuthSchema.STATE_ACTIVE,
                LocalDateTime.now(ZoneOffset.UTC));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE + "(workspace_id, id, code, builtin)"
                        + " VALUES (?, ?, ?, TRUE)",
                workspaceId.toBytes(), uuidBytes(READONLY_ROLE_ID), "readonly");
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE_ACTION + "(role_id, action) VALUES (?, ?)",
                uuidBytes(READONLY_ROLE_ID), Action.CONTRACT_READ.code());
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE_BINDING
                        + "(workspace_id, subject_type, subject_id, scope_type, scope_id, role_id, expires_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, NULL)",
                workspaceId.toBytes(), AuthSchema.SUBJECT_TYPE_USER, uuidBytes(READONLY_USER_ID),
                AuthSchema.SCOPE_TYPE_WORKSPACE, workspaceId.toBytes(), uuidBytes(READONLY_ROLE_ID));
    }

    /** 统计满足条件的审计行数（docs/04 §3：拒绝与失败经独立事务记录）。 */
    private long countAudit(String action, String decision, String reasonCode, ObjectId actorId) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM ")
                .append(AuthSchema.TABLE_AUDIT_EVENT).append(" WHERE action = ? AND decision = ?");
        Object[] params = reasonCode == null
                ? new Object[] {action, decision}
                : new Object[] {action, decision, reasonCode};
        if (reasonCode != null) {
            sql.append(" AND reason_code = ?");
        }
        if (actorId != null) {
            sql.append(" AND actor_id = ?");
            Object[] extended = new Object[params.length + 1];
            System.arraycopy(params, 0, extended, 0, params.length);
            extended[params.length] = actorId.toBytes();
            params = extended;
        }
        Long count = jdbc.queryForObject(sql.toString(), Long.class, params);
        return count == null ? 0L : count;
    }

    private static String bootstrapBody(String code, String username, String password, String displayName) {
        return "{\"code\":\"" + code + "\",\"username\":\"" + username + "\",\"password\":\"" + password
                + "\",\"displayName\":\"" + displayName + "\"}";
    }

    private static String loginBody(String username, String password) {
        return "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}";
    }

    private static String upsertBody(long expectedRev, ObjectId objectId) {
        return "{\"expectedRev\":" + expectedRev
                + ",\"changes\":[{\"op\":\"upsert\",\"object\":{\"irVersion\":1,\"id\":\""
                + objectId.value()
                + "\",\"kind\":\"document\",\"parentId\":null,\"orderKey\":\"0001\",\"title\":\"示例接口文档\"}}]}";
    }

    /** 从 MockMvc 结果里读取单个 JSON 字段（仅用于提取 bootstrap 返回的 userId）。 */
    private static String jsonPathValue(MvcResult result, String expression)
            throws java.io.UnsupportedEncodingException {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String key = expression.substring(expression.lastIndexOf('.') + 1);
        Matcher matcher = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]+)\"").matcher(body);
        assertThat(matcher.find()).as("响应应包含 %s：%s", expression, body).isTrue();
        return matcher.group(1);
    }

    /** UUID 按 BINARY(16) 大端存储，与 ObjectId.toBytes 的字节序一致。 */
    private static byte[] uuidBytes(UUID uuid) {
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }
}
