package io.specferry.apps.server.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Action;
import io.specferry.core.policy.IdentityProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.ByteBuffer;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 变更提交端到端（docs/01 §4「唯一写入口」）：Controller → RBAC 守卫（docs/04 §2）→ Service →
 * 真实 {@code JdbcRevisionStore} → 真实 MySQL（Flyway 执行 V1–V3 迁移）。
 *
 * <p>需要真实 MySQL 时设置环境变量 {@code SF_IT_MYSQL_URL}（可选 {@code SF_IT_MYSQL_USER} /
 * {@code SF_IT_MYSQL_PASSWORD}）；未设置时整个类跳过，默认构建不依赖数据库。
 *
 * <p>P0 起，提交主体经 {@code UserDirectory} 解析且写入需通过 {@code contract.write} 授权，
 * 因此每个用例前幂等播种：固定 ID 的用户 {@code user}、空间 {@code it-changes-ws}、内置 admin
 * 角色绑定与目标项目行（{@link AuthSchema} 常量保持口径一致）。每个用例使用随机项目/协作线，
 * 用例之间无顺序假设。
 */
@EnabledIfEnvironmentVariable(named = ChangeApiIt.ENV_URL, matches = ".+")
@SpringBootTest(properties = "specferry.limits.max-snapshot-objects=3")
@AutoConfigureMockMvc
@WithMockUser
class ChangeApiIt {

    static final String ENV_URL = "SF_IT_MYSQL_URL";
    private static final String ENV_USER = "SF_IT_MYSQL_USER";
    private static final String ENV_PASSWORD = "SF_IT_MYSQL_PASSWORD";

    private static final String HEX_64 = "^[0-9a-f]{64}$";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 固定 UUID 让播种幂等（重复运行 IT 时行已存在即更新）。 */
    private static final UUID USER_ID = UUID.fromString("1f2a3b4c-0001-4a01-8a01-000000000001");
    private static final UUID WORKSPACE_ID = UUID.fromString("1f2a3b4c-0002-4a02-8a02-000000000002");
    private static final UUID ROLE_ID = UUID.fromString("1f2a3b4c-0003-4a03-8a03-000000000003");
    private static final String WORKSPACE_SLUG = "it-changes-ws";
    private static final String PRINCIPAL = "user";
    private static final String SEED_PASSWORD = "it-seed-not-for-login";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    private io.specferry.core.model.revision.RevisionStore revisions;

    @Autowired
    private PasswordEncoder passwordEncoder;

    /** 变量缺失时给占位值避免 NPE——守卫已让用例跳过，不会真正连库。 */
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

    @BeforeEach
    void seedAuthData() {
        // docs/04 §2：提交主体与 RBAC 依赖 user_account/identity/workspace_member/role/role_binding
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_USER_ACCOUNT + "(id, display_name, state, created_at)"
                        + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                uuidBytes(USER_ID), PRINCIPAL, AuthSchema.STATE_ACTIVE, LocalDateTime.now(ZoneOffset.UTC));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_IDENTITY + "(user_id, issuer, subject, password_hash)"
                        + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE password_hash = VALUES(password_hash)",
                uuidBytes(USER_ID), IdentityProvider.LOCAL_ISSUER, PRINCIPAL, passwordEncoder.encode(SEED_PASSWORD));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_WORKSPACE + "(id, slug, state)"
                        + " VALUES (?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                uuidBytes(WORKSPACE_ID), WORKSPACE_SLUG, AuthSchema.STATE_ACTIVE);
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_WORKSPACE_MEMBER + "(workspace_id, user_id, state, joined_at)"
                        + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                uuidBytes(WORKSPACE_ID), uuidBytes(USER_ID), AuthSchema.STATE_ACTIVE, LocalDateTime.now(ZoneOffset.UTC));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE + "(workspace_id, id, code, builtin)"
                        + " VALUES (?, ?, ?, TRUE) ON DUPLICATE KEY UPDATE code = VALUES(code)",
                uuidBytes(WORKSPACE_ID), uuidBytes(ROLE_ID), AuthSchema.ROLE_ADMIN);
        for (Action action : Action.values()) {
            jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE_ACTION + "(role_id, action) VALUES (?, ?)"
                    + " ON DUPLICATE KEY UPDATE action = VALUES(action)", uuidBytes(ROLE_ID), action.code());
        }
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE_BINDING
                        + "(workspace_id, subject_type, subject_id, scope_type, scope_id, role_id, expires_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, NULL)"
                        + " ON DUPLICATE KEY UPDATE role_id = VALUES(role_id)",
                uuidBytes(WORKSPACE_ID), AuthSchema.SUBJECT_TYPE_USER, uuidBytes(USER_ID),
                AuthSchema.SCOPE_TYPE_WORKSPACE, uuidBytes(WORKSPACE_ID), uuidBytes(ROLE_ID));
    }

    /** 在固定空间内登记目标项目行（RBAC 需要从 project 反查空间归属）。 */
    private void seedProject(ObjectId projectId) {
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_PROJECT + "(id, workspace_id, slug, state, owner_id)"
                        + " VALUES (?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                projectId.toBytes(), uuidBytes(WORKSPACE_ID),
                "it-p-" + UUID.randomUUID().toString().substring(0, 8),
                AuthSchema.STATE_ACTIVE, uuidBytes(USER_ID));
    }

    /** 合法 upsert 请求体；对象 ID 可固定以便「同内容重提交」用例复用（docs/01 §2 扁平 IR 对象）。 */
    private static String upsertBody(long expectedRev, ObjectId objectId) {
        return "{\"expectedRev\":" + expectedRev
                + ",\"changes\":[{\"op\":\"upsert\",\"object\":{\"irVersion\":1,\"id\":\""
                + objectId.value()
                + "\",\"kind\":\"document\",\"parentId\":null,\"orderKey\":\"0001\",\"title\":\"示例接口文档\"}}]}";
    }

    @Test
    void assistantReadsOnlyTheGrantedLineAndRequiresCsrf() throws Exception {
        ObjectId project = ObjectId.newId();
        seedProject(project);
        String line = ObjectId.newId().value();
        String id = ObjectId.newId().value();
        String body = """
                {"expectedRev":0,"changes":[{"op":"upsert","object":{"irVersion":1,"id":"%s",
                "kind":"operation","parentId":null,"orderKey":"0001","protocol":"http",
                "contract":{"method":"GET","path":"/orders","responses":{"200":{"description":"OK"}}},
                "manual":{"summary":"查询订单"}}}]}
                """.formatted(id);
        mvc.perform(post(ChangeController.PATH, project.value(), line).with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        String assistant = "/api/v1/projects/" + project.value() + "/lines/" + line + "/assistant";
        String context = assistant + "/context";
        mvc.perform(get(context).param("rev", "1").param("objectId", id))
                .andExpect(status().isOk()).andExpect(jsonPath("$.mode").value("search"))
                .andExpect(jsonPath("$.rev").value(1)).andExpect(jsonPath("$.examples[0]").value("查询订单"))
                .andExpect(jsonPath("$.examples[1]").value("GET /orders"));
        mvc.perform(get(context).param("rev", "0")).andExpect(status().isUnprocessableEntity());
        mvc.perform(get(context).param("rev", "1").param("objectId", ObjectId.newId().value()))
                .andExpect(status().isUnprocessableEntity());
        String path = assistant + "/ask";
        String question = "{\"question\":\"订单\",\"rev\":1,\"mode\":\"search\"}";
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(question))
                .andExpect(status().isForbidden());
        mvc.perform(post(path).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(question))
                .andExpect(status().isOk()).andExpect(jsonPath("$.mode").value("search"))
                .andExpect(jsonPath("$.sources[0].id").value(id)).andExpect(jsonPath("$.sources[0].path").value("/orders"));
        mvc.perform(post(path).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"订单\",\"rev\":0}"))
                .andExpect(status().isUnprocessableEntity());
        jdbc.update("DELETE FROM " + AuthSchema.TABLE_ROLE_ACTION + " WHERE role_id=? AND action=?",
                uuidBytes(ROLE_ID), Action.CONTRACT_READ.code());
        try {
            mvc.perform(get(context).param("rev", "1")).andExpect(status().isForbidden());
            mvc.perform(post(path).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(question))
                    .andExpect(status().isForbidden());
        } finally {
            jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE_ACTION + "(role_id, action) VALUES (?, ?)",
                    uuidBytes(ROLE_ID), Action.CONTRACT_READ.code());
        }
    }

    @Test
    void firstUpsertOnFreshLineIsAcceptedWithRev1() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        mvc.perform(post(ChangeController.PATH, projectId.value(), ObjectId.newId().value())
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(upsertBody(0, ObjectId.newId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1))
                .andExpect(jsonPath("$.rootHash", matchesPattern(HEX_64)))
                .andExpect(jsonPath("$.replay").value(false));
    }

    @Test
    void sameKeySameBodyReplaysOriginalRevision() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        String lineId = ObjectId.newId().value();
        String idemKey = UUID.randomUUID().toString();
        String body = upsertBody(0, ObjectId.newId());

        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1))
                .andExpect(jsonPath("$.replay").value(false));

        // 同键同体重试：不增版，返回原 revision（docs/01 §4）
        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1))
                .andExpect(jsonPath("$.replay").value(true));
    }

    @Test
    void sameKeyDifferentBodyIsRejected() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        String lineId = ObjectId.newId().value();
        String idemKey = UUID.randomUUID().toString();
        ObjectId objectId = ObjectId.newId();

        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(upsertBody(0, objectId)))
                .andExpect(status().isOk());

        // 同键异体：语义摘要不同 → 409（docs/01 §4）
        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(upsertBody(1, objectId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.IDEM_KEY_CONFLICT));
    }

    @Test
    void staleExpectedRevIsRejectedAsConflict() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        mvc.perform(post(ChangeController.PATH, projectId.value(), ObjectId.newId().value())
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(upsertBody(99, ObjectId.newId())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.EXPECTED_REV_MISMATCH))
                .andExpect(jsonPath("$.message", containsString("0")));
    }

    @Test
    void identicalContentWithNewKeyDoesNotBumpRevision() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        String lineId = ObjectId.newId().value();
        ObjectId objectId = ObjectId.newId();
        String body = upsertBody(0, objectId);

        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1));

        // docs/01 §4「无语义变化不增版」：新幂等键重提交相同内容，水位不动
        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("expectedRev\":0", "expectedRev\":1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1))
                .andExpect(jsonPath("$.replay").value(false));
    }

    @Test
    void noEffectSubmissionKeepsIdempotencyReceipt() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        String lineId = ObjectId.newId().value();
        ObjectId objectId = ObjectId.newId();
        String firstBody = upsertBody(0, objectId);

        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(firstBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1));

        // 相同内容新键重提交：无效果不增版，但必须留下幂等回执
        String noopKey = UUID.randomUUID().toString();
        String noopBody = upsertBody(1, objectId);
        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, noopKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(noopBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1))
                .andExpect(jsonPath("$.replay").value(false));

        // 同键异体：即使上次无版本写入，也必须 409
        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, noopKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(upsertBody(1, ObjectId.newId())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.IDEM_KEY_CONFLICT));

        // 同键同体：重放原结果
        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, noopKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(noopBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1))
                .andExpect(jsonPath("$.replay").value(true));
    }

    @Test
    void replayReturnsHistoricalRevisionAndRootAfterLaterWrites() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        String lineId = ObjectId.newId().value();
        ObjectId objectId = ObjectId.newId();
        String key = UUID.randomUUID().toString();
        String firstBody = upsertBody(0, objectId);

        MvcResult first = mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(firstBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1))
                .andReturn();
        JsonNode firstJson = MAPPER.readTree(first.getResponse().getContentAsString());
        String firstRoot = firstJson.get("rootHash").asText();

        // 后续写入推进到 rev2
        MvcResult second = mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRev\":1,\"changes\":[{\"op\":\"upsert\",\"object\":{\"irVersion\":1,\"id\":\""
                                + ObjectId.newId().value()
                                + "\",\"kind\":\"document\",\"parentId\":null,\"orderKey\":\"0002\",\"title\":\"第二个文档\"}}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(2))
                .andReturn();
        String secondRoot = MAPPER.readTree(second.getResponse().getContentAsString()).get("rootHash").asText();
        assertThat(secondRoot).isNotEqualTo(firstRoot);

        // 重放旧请求：返回原提交 rev/root，同时给出当前 head 供前端判断是否过期
        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(firstBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1))
                .andExpect(jsonPath("$.rootHash").value(firstRoot))
                .andExpect(jsonPath("$.replay").value(true))
                .andExpect(jsonPath("$.currentRev").value(2))
                .andExpect(jsonPath("$.currentRootHash").value(secondRoot));
    }

    @Test
    void duplicateObjectIdInOneCommandIsRejected() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        ObjectId objectId = ObjectId.newId();
        String body = "{\"expectedRev\":0,\"changes\":["
                + upsertItem(objectId) + "," + upsertItem(objectId) + "]}";

        mvc.perform(post(ChangeController.PATH, projectId.value(), ObjectId.newId().value())
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED));
    }

    private static String upsertItem(ObjectId objectId) {
        return "{\"op\":\"upsert\",\"object\":{\"irVersion\":1,\"id\":\"" + objectId.value()
                + "\",\"kind\":\"document\",\"parentId\":null,\"orderKey\":\"0001\"}}";
    }

    /** UUID 按 BINARY(16) 大端存储，与 ObjectId.toBytes 的字节序一致。 */
    private static byte[] uuidBytes(UUID uuid) {
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }

    /** 只授予 contract.read + contract.write 的写者（无 manual.write / test.write）。 */
    private String seedLimitedWriter() {
        UUID userId = UUID.randomUUID();
        UUID roleId = UUID.randomUUID();
        String principal = "writer-" + userId.toString().substring(0, 8);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_USER_ACCOUNT + "(id, display_name, state, created_at)"
                        + " VALUES (?, ?, ?, ?)",
                uuidBytes(userId), principal, AuthSchema.STATE_ACTIVE, now);
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_IDENTITY + "(user_id, issuer, subject, password_hash)"
                        + " VALUES (?, ?, ?, ?)",
                uuidBytes(userId), IdentityProvider.LOCAL_ISSUER, principal, passwordEncoder.encode(SEED_PASSWORD));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_WORKSPACE_MEMBER + "(workspace_id, user_id, state, joined_at)"
                        + " VALUES (?, ?, ?, ?)",
                uuidBytes(WORKSPACE_ID), uuidBytes(userId), AuthSchema.STATE_ACTIVE, now);
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE + "(workspace_id, id, code, builtin)"
                        + " VALUES (?, ?, ?, FALSE)",
                uuidBytes(WORKSPACE_ID), uuidBytes(roleId), principal);
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE_ACTION + "(role_id, action) VALUES (?, ?)",
                uuidBytes(roleId), Action.CONTRACT_READ.code());
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE_ACTION + "(role_id, action) VALUES (?, ?)",
                uuidBytes(roleId), Action.CONTRACT_WRITE.code());
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE_BINDING
                        + "(workspace_id, subject_type, subject_id, scope_type, scope_id, role_id, expires_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, NULL)",
                uuidBytes(WORKSPACE_ID), AuthSchema.SUBJECT_TYPE_USER, uuidBytes(userId),
                AuthSchema.SCOPE_TYPE_WORKSPACE, uuidBytes(WORKSPACE_ID), uuidBytes(roleId));
        return principal;
    }

    private static String operationBody(long expectedRev, ObjectId objectId, String path, String summary,
            String ifDigest) {
        StringBuilder change = new StringBuilder("{\"op\":\"upsert\"");
        if (ifDigest != null) {
            change.append(",\"ifDigest\":\"").append(ifDigest).append('"');
        }
        change.append(",\"object\":{\"irVersion\":1,\"id\":\"").append(objectId.value())
                .append("\",\"kind\":\"operation\",\"parentId\":null,\"orderKey\":\"a100\",")
                .append("\"protocol\":\"http\",\"contract\":{\"method\":\"GET\",\"path\":\"").append(path)
                .append("\"}");
        if (summary != null) {
            change.append(",\"manual\":{\"summary\":\"").append(summary).append("\"}");
        }
        change.append("}}");
        return "{\"expectedRev\":" + expectedRev + ",\"changes\":[" + change + "]}";
    }

    @Test
    void concurrentSubmitsWithSameExpectedRevOnlyOneWins() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        String lineId = ObjectId.newId().value();
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> submit = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                                .with(user(PRINCIPAL))
                                .with(csrf())
                                .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(upsertBody(0, ObjectId.newId())))
                        .andReturn().getResponse().getStatus();
            };
            Future<Integer> first = pool.submit(submit);
            Future<Integer> second = pool.submit(submit);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Integer> statuses = List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
            assertThat(statuses).containsExactlyInAnyOrder(200, 409);
            Long headRev = jdbc.queryForObject(
                    "SELECT head_rev FROM project_line WHERE project_id = ? AND line_id = ?",
                    Long.class, projectId.toBytes(), ObjectId.of(lineId).toBytes());
            assertThat(headRev).isEqualTo(1L);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentSameIdempotencyKeyAndBodyReplaysWithoutSecondRevision() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        String lineId = ObjectId.newId().value();
        String idemKey = UUID.randomUUID().toString();
        String body = upsertBody(0, ObjectId.newId());
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<MvcResult> submit = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                                .with(user(PRINCIPAL))
                                .with(csrf())
                                .header(ChangeController.IDEMPOTENCY_KEY_HEADER, idemKey)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                        .andReturn();
            };
            Future<MvcResult> first = pool.submit(submit);
            Future<MvcResult> second = pool.submit(submit);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<MvcResult> results = List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
            assertThat(results).allSatisfy(result -> {
                assertThat(result.getResponse().getStatus()).isEqualTo(200);
                JsonNode json = MAPPER.readTree(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
                assertThat(json.get("rev").asLong()).isEqualTo(1L);
            });
            List<Boolean> replays = results.stream().map(result -> {
                try {
                    return MAPPER.readTree(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                            .get("replay").asBoolean();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }).toList();
            assertThat(replays).containsExactlyInAnyOrder(false, true);
            Long headRev = jdbc.queryForObject(
                    "SELECT head_rev FROM project_line WHERE project_id = ? AND line_id = ?",
                    Long.class, projectId.toBytes(), ObjectId.of(lineId).toBytes());
            assertThat(headRev).isEqualTo(1L);
            Integer changeSets = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM change_set WHERE project_id = ? AND line_id = ? AND rev = 1",
                    Integer.class, projectId.toBytes(), ObjectId.of(lineId).toBytes());
            assertThat(changeSets).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void staleIfDigestIsRejectedAsObjectDigestMismatch() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        String lineId = ObjectId.newId().value();
        ObjectId objectId = ObjectId.newId();

        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(folderBody(0, objectId, "订单", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1));

        // 基于当前 rev 但对象摘要已过期：不得静默覆盖
        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(folderBody(1, objectId, "订单（覆盖）", "0".repeat(64))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.OBJECT_DIGEST_MISMATCH));
    }

    @Test
    void fieldWritePermissionsRequireManualAndTestActions() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        String lineId = ObjectId.newId().value();
        String writer = seedLimitedWriter();
        ObjectId operationId = ObjectId.newId();

        // 管理员（全动作）创建带 manual 说明的 operation → rev1
        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(operationBody(0, operationId, "/orders", "查询订单", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1));

        // 仅 contract.write：原样保留已有 manual 字段、只改 contract 字段 → 允许（rev2）
        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(user(writer))
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(operationBody(1, operationId, "/orders/{id}", "查询订单", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(2));

        // 修改 manual 说明要求 manual.write → 403，且不产生新版本
        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(user(writer))
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(operationBody(2, operationId, "/orders/{id}", "订单详情", null)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ApiError.FORBIDDEN));

        // 携带 manual 的新增同样被拒绝
        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(user(writer))
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(operationBody(2, ObjectId.newId(), "/orders/new", "新建订单", null)))
                .andExpect(status().isForbidden());

        // 样例对象要求 test.write
        ObjectId exampleId = ObjectId.newId();
        mvc.perform(post(ChangeController.PATH, projectId.value(), lineId)
                        .with(user(writer))
                        .with(csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedRev\":2,\"changes\":[{\"op\":\"upsert\",\"object\":"
                                + "{\"irVersion\":1,\"id\":\"" + exampleId.value() + "\",\"kind\":\"example\","
                                + "\"parentId\":null,\"orderKey\":\"b100\",\"title\":\"样例\"}}]}"))
                .andExpect(status().isForbidden());

        // 拒绝后协作线水位仍为 2
        Long headRev = jdbc.queryForObject(
                "SELECT head_rev FROM project_line WHERE project_id = ? AND line_id = ?",
                Long.class, projectId.toBytes(), ObjectId.of(lineId).toBytes());
        assertThat(headRev).isEqualTo(2L);
    }

    private static String folderBody(long expectedRev, ObjectId objectId, String name, String ifDigest) {
        StringBuilder change = new StringBuilder("{\"op\":\"upsert\"");
        if (ifDigest != null) {
            change.append(",\"ifDigest\":\"").append(ifDigest).append('"');
        }
        change.append(",\"object\":{\"irVersion\":1,\"id\":\"").append(objectId.value())
                .append("\",\"kind\":\"folder\",\"parentId\":null,\"orderKey\":\"0100\",\"name\":\"")
                .append(name).append("\"}}");
        return "{\"expectedRev\":" + expectedRev + ",\"changes\":[" + change + "]}";
    }

    @Test
    void changingFolderKindRequiresMovingChildrenInSameCommit() throws Exception {
        ObjectId project = ObjectId.newId(), line = ObjectId.newId();
        ObjectId folder = ObjectId.newId(), child = ObjectId.newId();
        seedProject(project);
        var initial = (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(folderBody(0, folder, "folder", null));
        var childOp = MAPPER.readTree(upsertBody(0, child)).at("/changes/0");
        var nested = childOp.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) nested.get("object")).put("parentId", folder.value());
        initial.withArray("changes").add(nested);
        submit(project, line, initial.toString()).andExpect(status().isOk());
        submit(project, line, folderBody(1, folder, "renamed", null)).andExpect(status().isOk());
        submit(project, line, upsertBody(2, folder)).andExpect(status().isUnprocessableEntity());
        var move = (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(upsertBody(2, folder));
        move.withArray("changes").add(childOp);
        submit(project, line, move.toString()).andExpect(status().isOk()).andExpect(jsonPath("$.rev").value(3));
    }

    private org.springframework.test.web.servlet.ResultActions submit(ObjectId project, ObjectId line, String body)
            throws Exception {
        return mvc.perform(post(ChangeController.PATH, project.value(), line.value()).with(csrf())
                .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    void pageLimitDoesNotCapLineAndPagesStayAtOriginalRevision() throws Exception {
        ObjectId project = ObjectId.newId(), line = ObjectId.newId();
        seedProject(project);
        for (int j = 0; j < 4; j++) {
            submit(project, line, upsertBody(j, ObjectId.newId())).andExpect(status().isOk());
        }
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                ProjectController.PATH_SNAPSHOT, project.value(), line.value()))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("SNAPSHOT_TOO_LARGE"));
        JsonNode first = page(project, line, 0, 4);
        submit(project, line, upsertBody(4, ObjectId.newId())).andExpect(status().isOk());
        JsonNode second = page(project, line, 3, 4);
        assertThat(first.get("objects").size()).isEqualTo(3);
        assertThat(second.get("objects").size()).isOne();
        assertThat(second.get("rootHash")).isEqualTo(first.get("rootHash"));
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (JsonNode part : List.of(first, second)) {
            part.get("objects").forEach(o -> ids.add(o.at("/object/id").asText()));
        }
        assertThat(ids).isSorted().doesNotHaveDuplicates();
    }

    private JsonNode page(ObjectId project, ObjectId line, int offset, long rev) throws Exception {
        return MAPPER.readTree(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                ProjectController.PATH_SNAPSHOT, project.value(), line.value())
                .param("offset", String.valueOf(offset)).param("limit", "3").param("rev", String.valueOf(rev)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    @Test
    void archiveWinsBeforeCommitButReceiptCanStillReplay() throws Exception {
        for (boolean archiveProject : List.of(false, true)) {
            ObjectId project = ObjectId.newId(), line = ObjectId.newId();
            seedProject(project);
            var request = post(ChangeController.PATH, project.value(), line.value()).with(csrf())
                    .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                    .contentType(MediaType.APPLICATION_JSON).content(upsertBody(0, ObjectId.newId()));
            mvc.perform(request).andExpect(status().isOk());
            var pool = Executors.newSingleThreadExecutor();
            var locked = new CountDownLatch(1);
            var commit = new CountDownLatch(1);
            try {
                var archive = pool.submit(() -> {
                    try (var conn = jdbc.getDataSource().getConnection()) {
                        conn.setAutoCommit(false);
                        try (var statement = conn.prepareStatement(archiveProject
                                ? "UPDATE project SET state='ARCHIVED' WHERE id=?"
                                : "UPDATE project_line SET archived_at=NOW() WHERE project_id=?")) {
                            statement.setBytes(1, project.toBytes());
                            statement.executeUpdate();
                            locked.countDown();
                            assertThat(commit.await(10, TimeUnit.SECONDS)).isTrue();
                            conn.commit();
                        }
                    }
                    return true;
                });
                assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
                // 业务校验完成、版本事务开始前精确放行归档，复现请求前检查无法覆盖的时序。
                org.mockito.Mockito.doAnswer(call -> {
                    commit.countDown();
                    assertThat(archive.get(10, TimeUnit.SECONDS)).isTrue();
                    return call.callRealMethod();
                }).when(revisions).apply(org.mockito.ArgumentMatchers.argThat(
                        cmd -> cmd != null && cmd.projectId().equals(project) && cmd.expectedRev() == 1));
                submit(project, line, upsertBody(1, ObjectId.newId())).andExpect(status().isConflict())
                        .andExpect(jsonPath("$.code").value(archiveProject ? "PROJECT_ARCHIVED" : "LINE_ARCHIVED"));
                assertThat(archive.get(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                commit.countDown();
                pool.shutdownNow();
            }
            mvc.perform(request).andExpect(status().isOk()).andExpect(jsonPath("$.replay").value(true));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox WHERE project_id=?", Long.class,
                    project.toBytes())).isOne();
        }
    }
}
