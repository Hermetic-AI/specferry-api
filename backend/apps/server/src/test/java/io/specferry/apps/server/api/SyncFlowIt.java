package io.specferry.apps.server.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.apps.server.auth.AuthController;
import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.core.model.IrObjectMapper;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.ChangeCommand;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.policy.Action;
import io.specferry.core.policy.IdentityProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.Cookie;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Git 双向同步端到端（docs/01 §5「同步协议与恢复」）：绑定 → 空线全量计划 → 本地新增 apply →
 * ack 推进基线与代次 → 远端（直调 {@code RevisionStore}）改动进差量 → 双端改动手工合并 apply →
 * 空同步与无效果不增版 → 同 runId 重放、旧代次 409 BASE_EXPIRED、run 视图 → 删除流墓碑差量。
 * 走真实 MySQL（Flyway V1–V4）。
 *
 * <p>需要真实 MySQL 时设置环境变量 {@code SF_IT_MYSQL_URL}（可选 {@code SF_IT_MYSQL_USER} /
 * {@code SF_IT_MYSQL_PASSWORD}）；未设置时整类跳过，默认构建不依赖数据库。播种口径与
 * {@code ImportExportApiIt} 一致（固定 ID + ON DUPLICATE KEY）。合并引擎（core.merge）由并行
 * 工单开发，本 IT 的「本地侧改动」按协议手工构造合并结果，不依赖合并实现。
 *
 * <p>用例按 {@code @Order} 串联同一项目/协作线/绑定的生命周期：plan 冻结水位 R、apply 以 runId
 * 幂等、ack 推进 (baseRev, baseRoot, generation)，防漂移令牌按服务端同口径在测试侧重算。
 */
@EnabledIfEnvironmentVariable(named = SyncFlowIt.ENV_URL, matches = ".+")
@SpringBootTest
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SyncFlowIt {

    static final String ENV_URL = "SF_IT_MYSQL_URL";
    private static final String ENV_USER = "SF_IT_MYSQL_USER";
    private static final String ENV_PASSWORD = "SF_IT_MYSQL_PASSWORD";

    private static final String CSRF_COOKIE = "XSRF-TOKEN";
    private static final String CSRF_HEADER = "X-XSRF-TOKEN";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 固定 UUID 让播种幂等（重复运行 IT 时行已存在即更新）。 */
    private static final UUID ADMIN_USER_ID = UUID.fromString("5e6f7081-0001-4e01-8e01-000000000001");
    private static final UUID WORKSPACE_ID = UUID.fromString("5e6f7081-0002-4e02-8e02-000000000002");
    private static final UUID ADMIN_ROLE_ID = UUID.fromString("5e6f7081-0003-4e03-8e03-000000000003");

    private static final String WORKSPACE_SLUG = "it-sync-ws";
    private static final String ADMIN_USERNAME = "syncer";
    private static final String ADMIN_PASSWORD = "it-sync-admin-1";

    private static final String REF_MAIN = "refs/heads/main";
    private static final String LOCAL_HEAD_1 = "3e4a5f6b7c8d9e0f1a2b3c4d5e6f7081";
    private static final String ORDER_KEY = "a100";

    /** 用例间共享的生命周期状态（按 @Order 串联）。 */
    private static ObjectId projectId;
    private static ObjectId lineId;
    private static MockHttpSession adminSession;
    private static String adminCsrf;
    private static ObjectId objectId;
    private static String remoteRootHex3;
    private static UUID runId3;
    private static String planToken3;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private RevisionStore revisionStore;

    @Autowired
    private ObjectMapper objectMapper;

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
        // docs/04 §2：同步端点经 PROJECT_SYNC 授权，播种管理员绑定全部动作
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_USER_ACCOUNT + "(id, display_name, state, created_at)"
                        + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                uuidBytes(ADMIN_USER_ID), ADMIN_USERNAME, AuthSchema.STATE_ACTIVE, LocalDateTime.now(ZoneOffset.UTC));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_IDENTITY + "(user_id, issuer, subject, password_hash)"
                        + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE password_hash = VALUES(password_hash)",
                uuidBytes(ADMIN_USER_ID), IdentityProvider.LOCAL_ISSUER, ADMIN_USERNAME,
                passwordEncoder.encode(ADMIN_PASSWORD));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_WORKSPACE + "(id, slug, state)"
                        + " VALUES (?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                uuidBytes(WORKSPACE_ID), WORKSPACE_SLUG, AuthSchema.STATE_ACTIVE);
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_WORKSPACE_MEMBER + "(workspace_id, user_id, state, joined_at)"
                        + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                uuidBytes(WORKSPACE_ID), uuidBytes(ADMIN_USER_ID), AuthSchema.STATE_ACTIVE,
                LocalDateTime.now(ZoneOffset.UTC));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE + "(workspace_id, id, code, builtin)"
                        + " VALUES (?, ?, ?, TRUE) ON DUPLICATE KEY UPDATE code = VALUES(code)",
                uuidBytes(WORKSPACE_ID), uuidBytes(ADMIN_ROLE_ID), AuthSchema.ROLE_ADMIN);
        for (Action action : Action.values()) {
            jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE_ACTION + "(role_id, action) VALUES (?, ?)"
                    + " ON DUPLICATE KEY UPDATE action = VALUES(action)", uuidBytes(ADMIN_ROLE_ID), action.code());
        }
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE_BINDING
                        + "(workspace_id, subject_type, subject_id, scope_type, scope_id, role_id, expires_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, NULL)"
                        + " ON DUPLICATE KEY UPDATE role_id = VALUES(role_id)",
                uuidBytes(WORKSPACE_ID), AuthSchema.SUBJECT_TYPE_USER, uuidBytes(ADMIN_USER_ID),
                AuthSchema.SCOPE_TYPE_WORKSPACE, uuidBytes(WORKSPACE_ID), uuidBytes(ADMIN_ROLE_ID));
    }

    /**
     * 清理本项目的 outbox 行：同步 apply 经版本存储写入即时到期的 PENDING 事件，而
     * {@code JdbcOutboxDispatcherIT} 按「全局到期行」断言 pollOnce 次数（共享同一 MySQL 实例，
     * Gradle 并行跑两个模块的测试任务）。每个用例结束即清场，避免污染其他 IT 的水位计数。
     */
    @AfterEach
    void cleanSyncOutboxRows() {
        if (projectId != null && lineId != null) {
            jdbc.update("DELETE FROM outbox WHERE project_id = ? AND line_id = ?",
                    projectId.toBytes(), lineId.toBytes());
        }
    }

    /** 在固定空间内登记目标项目行（RBAC 需要从 project 反查空间归属；同步主体也取 owner）。 */
    private void seedProject(ObjectId id) {
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_PROJECT + "(id, workspace_id, slug, state, owner_id)"
                        + " VALUES (?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                id.toBytes(), uuidBytes(WORKSPACE_ID), "it-sync-" + UUID.randomUUID().toString().substring(0, 8),
                AuthSchema.STATE_ACTIVE, uuidBytes(ADMIN_USER_ID));
    }

    // ------------------------------------------------------------------
    // 场景 1：绑定 → 空线全量计划 → 本地新增 apply → ack
    // ------------------------------------------------------------------

    @Test
    @Order(1)
    void bindingPlanApplyAndAckOnEmptyLine() throws Exception {
        adminSession = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        projectId = ObjectId.newId();
        seedProject(projectId);
        lineId = ObjectId.newId();

        // 首次绑定：base=0、generation=0、baseRoot=空线根摘要、baseHead=null
        JsonNode binding = postJson(SyncController.PATH_BINDINGS,
                bindingBody(projectId, lineId, REF_MAIN));
        assertThat(binding.get("baseRev").asLong()).isZero();
        assertThat(binding.get("generation").asLong()).isZero();
        assertThat(binding.get("baseRoot").asText()).isEqualTo(ObjectDigest.emptyRoot().toHex());
        assertThat(binding.get("baseHead").isNull()).isTrue();

        // 幂等：同唯一键再建一次返回现有绑定
        JsonNode again = postJson(SyncController.PATH_BINDINGS,
                bindingBody(projectId, lineId, REF_MAIN));
        assertThat(again.get("baseRev").asLong()).isZero();
        assertThat(again.get("generation").asLong()).isZero();

        // 空线计划：R=0，全量导出为空
        JsonNode plan = plan(projectId, lineId);
        assertThat(plan.get("baseRev").asLong()).isZero();
        assertThat(plan.get("remoteRev").asLong()).isZero();
        assertThat(plan.get("remoteRoot").asText()).isEqualTo(ObjectDigest.emptyRoot().toHex());
        assertThat(plan.get("generation").asLong()).isZero();
        assertThat(plan.get("changes").size()).isZero();
        String token0 = plan.get("planToken").asText();
        assertThat(token0).hasSize(64);

        // 本地新增对象 A：apply（expectedRev=0）→ rev=1、replay=false、服务端独立算根摘要
        objectId = ObjectId.newId();
        ObjectNode local = operation(objectId, "/orders/{id}", "查询订单");
        Sha256Digest localDigest = digestOf(local);
        Sha256Digest root1 = ObjectDigest.root(Map.of(objectId, localDigest));
        UUID runId1 = UUID.randomUUID();
        JsonNode applied = apply(runId1, 0L, 0L, 0L, token0, LOCAL_HEAD_1,
                changes(upsertChange(local)));
        assertThat(applied.get("rev").asLong()).isEqualTo(1L);
        assertThat(applied.get("replay").asBoolean()).isFalse();
        assertThat(applied.get("rootHash").asText()).isEqualTo(root1.toHex());

        // ack：基线推进到 1，代次 +1
        JsonNode acked = ack(runId1, "sync-c1", 1L, root1);
        assertThat(acked.get("baseRev").asLong()).isEqualTo(1L);
        assertThat(acked.get("generation").asLong()).isEqualTo(1L);
        assertThat(acked.get("baseHead").asText()).isEqualTo("sync-c1");
        assertThat(acked.get("baseRoot").asText()).isEqualTo(root1.toHex());
    }

    // ------------------------------------------------------------------
    // 场景 2：远端（直调 RevisionStore）改 A → R=2，plan 差量恰含 A 最新 payload
    // ------------------------------------------------------------------

    @Test
    @Order(2)
    void remoteChangeAppearsInPlanDelta() throws Exception {
        ObjectNode remote = operation(objectId, "/v2/orders/{id}", "查询订单");
        Sha256Digest remoteDigest = digestOf(remote);
        ChangeResultView applied = applyDirect(1L, new ChangeOp.Upsert(
                IrObjectMapper.fromFlat(remote), null));
        assertThat(applied.rev()).isEqualTo(2L);

        JsonNode plan = plan(projectId, lineId);
        assertThat(plan.get("baseRev").asLong()).isEqualTo(1L);
        assertThat(plan.get("remoteRev").asLong()).isEqualTo(2L);
        assertThat(plan.get("generation").asLong()).isEqualTo(1L);
        assertThat(plan.get("changes").size()).isEqualTo(1);

        JsonNode change = plan.get("changes").get(0);
        assertThat(change.get("objectId").asText()).isEqualTo(objectId.value());
        assertThat(change.get("deleted").asBoolean()).isFalse();
        assertThat(change.get("digest").asText()).isEqualTo(remoteDigest.toHex());
        // payload 为扁平形态（外层固定键与 payload 同层），恰为远端最新版本
        JsonNode payload = change.get("payload");
        assertThat(payload.get("irVersion").asInt()).isEqualTo(1);
        assertThat(payload.get("id").asText()).isEqualTo(objectId.value());
        assertThat(payload.get("kind").asText()).isEqualTo(ObjectKind.OPERATION.code());
        assertThat(payload.get("orderKey").asText()).isEqualTo(ORDER_KEY);
        assertThat(payload.get("contract").get("path").asText()).isEqualTo("/v2/orders/{id}");
    }

    // ------------------------------------------------------------------
    // 场景 3：本地也改 A（另一字段）→ 手工合并完整 payload → apply → rev=3、根摘要独立核对
    // ------------------------------------------------------------------

    @Test
    @Order(3)
    void mergedApplyAdvancesToRevThreeAndAcks() throws Exception {
        JsonNode plan = plan(projectId, lineId);
        assertThat(plan.get("baseRev").asLong()).isEqualTo(1L);
        String planToken = plan.get("planToken").asText();
        planToken3 = planToken;

        // 手工合并：远端的 contract.path + 本地新改的 manual.summary（并行合并引擎未就绪，按协议构造）
        ObjectNode merged = operation(objectId, "/v2/orders/{id}", "按编号查询");
        Sha256Digest mergedDigest = digestOf(merged);
        Sha256Digest root3 = ObjectDigest.root(Map.of(objectId, mergedDigest));

        runId3 = UUID.randomUUID();
        JsonNode applied = apply(runId3, 1L, 2L, 1L, planToken, "3e4a-merged",
                changes(upsertChange(merged)));
        assertThat(applied.get("rev").asLong()).isEqualTo(3L);
        assertThat(applied.get("replay").asBoolean()).isFalse();
        // 服务端独立计算摘要：与测试侧按活动集重算的根摘要一致
        assertThat(applied.get("rootHash").asText()).isEqualTo(root3.toHex());
        remoteRootHex3 = root3.toHex();

        JsonNode acked = ack(runId3, "sync-c3", 3L, root3);
        assertThat(acked.get("baseRev").asLong()).isEqualTo(3L);
        assertThat(acked.get("generation").asLong()).isEqualTo(2L);
    }

    // ------------------------------------------------------------------
    // 场景 4：空同步（changes 空）与无效果 apply（rev 不增）
    // ------------------------------------------------------------------

    @Test
    @Order(4)
    void emptySyncAndNoEffectApplyDoNotBumpRev() throws Exception {
        JsonNode plan = plan(projectId, lineId);
        assertThat(plan.get("baseRev").asLong()).isEqualTo(3L);
        assertThat(plan.get("remoteRev").asLong()).isEqualTo(3L);
        assertThat(plan.get("remoteRoot").asText()).isEqualTo(remoteRootHex3);
        assertThat(plan.get("generation").asLong()).isEqualTo(2L);
        assertThat(plan.get("changes").size()).isZero();

        // 无效果变更：与当前活动版本内容一致的同内容 upsert → rev 不增、replay=false（无效果语义）
        ObjectNode same = operation(objectId, "/v2/orders/{id}", "按编号查询");
        UUID runId4 = UUID.randomUUID();
        JsonNode applied = apply(runId4, 3L, 3L, 2L, plan.get("planToken").asText(), "3e4a-noop",
                changes(upsertChange(same)));
        assertThat(applied.get("rev").asLong()).isEqualTo(3L);
        assertThat(applied.get("replay").asBoolean()).isFalse();
        assertThat(applied.get("rootHash").asText()).isEqualTo(remoteRootHex3);

        JsonNode acked = ack(runId4, "sync-c4", 3L, Sha256Digest.ofHex(remoteRootHex3));
        assertThat(acked.get("baseRev").asLong()).isEqualTo(3L);
        assertThat(acked.get("generation").asLong()).isEqualTo(3L);
    }

    // ------------------------------------------------------------------
    // 场景 5：同 runId 重放、旧 generation 409 BASE_EXPIRED、run 视图
    // ------------------------------------------------------------------

    @Test
    @Order(5)
    void replayRunStaleGenerationAndRunView() throws Exception {
        // ACK 丢失后的恢复：同 runId 必须携带与首次 apply 完全一致的输入才重放旧结果
        ObjectNode merged = operation(objectId, "/v2/orders/{id}", "按编号查询");
        JsonNode replay = apply(runId3, 1L, 2L, 1L, planToken3, "3e4a-merged",
                changes(upsertChange(merged)));
        assertThat(replay.get("replay").asBoolean()).isTrue();
        assertThat(replay.get("rev").asLong()).isEqualTo(3L);

        // 同 runId 但对象内容发生变化：409 拒绝，不能把旧结果当作新改动回执
        ObjectNode altered = operation(objectId, "/v2/orders/{id}", "按编号查询-改");
        mvc.perform(post(SyncController.PATH_APPLY)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(applyBody(runId3, 1L, 2L, 1L,
                                planToken3, "3e4a-merged", changes(upsertChange(altered))))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.BASE_EXPIRED));

        // 旧 generation 的新 runId：409 BASE_EXPIRED（提示重新 plan）
        mvc.perform(post(SyncController.PATH_APPLY)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(applyBody(UUID.randomUUID(), 3L, 3L,
                                1L, tokenFor(3L, remoteRootHex3, 3L), "3e4a-stale",
                                changes(deleteChange(objectId))))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.BASE_EXPIRED))
                .andExpect(jsonPath("$.message", org.hamcrest.Matchers.containsString("重新 plan")));

        // run 视图（崩溃恢复入口）：ACKED 且字段与提交/确认结果一致
        mvc.perform(get(SyncController.PATH_RUN, runId3)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runId").value(runId3.toString()))
                .andExpect(jsonPath("$.state").value("ACKED"))
                .andExpect(jsonPath("$.expectedRev").value(2))
                .andExpect(jsonPath("$.resultRev").value(3))
                .andExpect(jsonPath("$.resultRoot").value(remoteRootHex3))
                .andExpect(jsonPath("$.resultHead").value("sync-c3"));

        // 未知 run：404
        mvc.perform(get(SyncController.PATH_RUN, UUID.randomUUID())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ApiError.NOT_FOUND));
    }

    // ------------------------------------------------------------------
    // 场景 6：删除流——apply 删除 → plan 出现墓碑差量 → ack 推进
    // ------------------------------------------------------------------

    @Test
    @Order(6)
    void deleteFlowShowsTombstoneDelta() throws Exception {
        // apply 删除（expectedRev=3 与当前水位一致）
        UUID runId6 = UUID.randomUUID();
        JsonNode applied = apply(runId6, 3L, 3L, 3L, tokenFor(3L, remoteRootHex3, 3L), "3e4a-del",
                changes(deleteChange(objectId)));
        assertThat(applied.get("rev").asLong()).isEqualTo(4L);
        assertThat(applied.get("replay").asBoolean()).isFalse();
        // 活动集清空：根摘要回到空线根摘要
        assertThat(applied.get("rootHash").asText()).isEqualTo(ObjectDigest.emptyRoot().toHex());

        // ACK 前的 plan：绑定基线仍是 3，删除以墓碑差量出现（deleted=true、payload=null、墓碑摘要）
        JsonNode plan = plan(projectId, lineId);
        assertThat(plan.get("baseRev").asLong()).isEqualTo(3L);
        assertThat(plan.get("remoteRev").asLong()).isEqualTo(4L);
        assertThat(plan.get("changes").size()).isEqualTo(1);
        JsonNode change = plan.get("changes").get(0);
        assertThat(change.get("objectId").asText()).isEqualTo(objectId.value());
        assertThat(change.get("deleted").asBoolean()).isTrue();
        assertThat(change.get("payload").isNull()).isTrue();
        assertThat(change.get("digest").asText()).isEqualTo(ObjectDigest.tombstone().toHex());

        // ack：基线推进到 4、代次 +1；此后 plan 无差量（空同步）
        JsonNode acked = ack(runId6, "sync-c6", 4L, ObjectDigest.emptyRoot());
        assertThat(acked.get("baseRev").asLong()).isEqualTo(4L);
        assertThat(acked.get("generation").asLong()).isEqualTo(4L);

        JsonNode empty = plan(projectId, lineId);
        assertThat(empty.get("baseRev").asLong()).isEqualTo(4L);
        assertThat(empty.get("remoteRev").asLong()).isEqualTo(4L);
        assertThat(empty.get("changes").size()).isZero();
    }

    // ------------------------------------------------------------------
    // 场景 7：绑定详情 → PATCH 更新 ref/subdir（重置基线）→ 禁用后更新/plan 拒绝
    // ------------------------------------------------------------------

    @Test
    @Order(7)
    void bindingDetailUpdateAndDisabledRejection() throws Exception {
        List<String> bindingIds = jdbc.query(
                "SELECT id FROM sync_binding WHERE project_id = ? AND line_id = ?",
                (rs, rowNum) -> ObjectId.fromBytes(rs.getBytes("id")).value(),
                projectId.toBytes(), lineId.toBytes());
        assertThat(bindingIds).hasSize(1);
        String bindingId = bindingIds.get(0);

        // 详情：返回单个绑定（含基线与代次）
        mvc.perform(get(SyncController.PATH_BINDING, bindingId)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bindingId").value(bindingId))
                .andExpect(jsonPath("$.ref").value(REF_MAIN))
                .andExpect(jsonPath("$.subdir").value(""))
                .andExpect(jsonPath("$.baseRev").value(4))
                .andExpect(jsonPath("$.generation").value(4))
                .andExpect(jsonPath("$.disabled").value(false));

        // PATCH 同时更新 ref 与 subdir：重置基线并增加代次
        mvc.perform(patch(SyncController.PATH_BINDING, bindingId)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ref\":\"refs/heads/release\",\"subdir\":\"docs\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ref").value("refs/heads/release"))
                .andExpect(jsonPath("$.subdir").value("docs"))
                .andExpect(jsonPath("$.baseRev").value(0))
                .andExpect(jsonPath("$.baseHead").doesNotExist())
                .andExpect(jsonPath("$.generation").value(5))
                .andExpect(jsonPath("$.disabled").value(false));

        // 只改 ref：省略的 subdir 保持原值
        mvc.perform(patch(SyncController.PATH_BINDING, bindingId)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ref\":\"refs/heads/main\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ref").value("refs/heads/main"))
                .andExpect(jsonPath("$.subdir").value("docs"));

        // 两项都未提供：422 校验失败
        mvc.perform(patch(SyncController.PATH_BINDING, bindingId)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED));

        // 更新后 plan 重新建立基线，且数据库行已使用新值
        JsonNode plan = plan(projectId, lineId);
        assertThat(plan.get("baseRev").asLong()).isZero();
        assertThat(plan.get("generation").asLong()).isEqualTo(6L);
        assertThat(plan.get("changes").size()).isZero();
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT ref, subdir FROM sync_binding WHERE id = ?",
                uuidBytes(ObjectId.of(bindingId).toUuid()));
        assertThat(row.get("ref")).isEqualTo("refs/heads/main");
        assertThat(row.get("subdir")).isEqualTo("docs");

        // 禁用绑定后：详情仍可查（disabled=true），更新与 plan 一律 409 BASE_EXPIRED
        mvc.perform(delete(SyncController.PATH_BINDING, bindingId)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.disabled").value(true));

        mvc.perform(get(SyncController.PATH_BINDING, bindingId)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.disabled").value(true));

        mvc.perform(patch(SyncController.PATH_BINDING, bindingId)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ref\":\"refs/heads/release\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.BASE_EXPIRED));

        mvc.perform(post(SyncController.PATH_PLAN)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":\"" + projectId.value() + "\",\"lineId\":\""
                                + lineId.value() + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.BASE_EXPIRED));

        // 审计（B06/B20）：创建/更新/禁用与 apply/ack 均有事件落库，资源类型与结论正确
        List<String> actions = jdbc.queryForList(
                "SELECT action FROM audit_event WHERE project_id = ?", String.class, projectId.toBytes());
        assertThat(actions).contains("sync.binding.create", "sync.binding.update",
                "sync.binding.disable", "sync.run.apply", "sync.run.ack");
        List<String> updateResourceTypes = jdbc.queryForList(
                "SELECT resource_type FROM audit_event WHERE project_id = ? AND action = 'sync.binding.update'",
                String.class, projectId.toBytes());
        assertThat(updateResourceTypes).containsOnly("sync_binding");
    }

    // ------------------------------------------------------------------
    // HTTP 辅助
    // ------------------------------------------------------------------

    /** 真实登录（Argon2id）换取会话与 CSRF 令牌（docs/04 §3）。 */
    private MockHttpSession login(String username, String password) throws Exception {
        MvcResult result = mvc.perform(post(AuthController.PATH_LOGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        MockHttpSession session = (MockHttpSession) result.getRequest().getSession(false);
        assertThat(session).as("登录成功应创建 HttpSession").isNotNull();
        adminCsrf = result.getResponse().getCookie(CSRF_COOKIE).getValue();
        return session;
    }

    /** POST JSON 并断言 200，返回响应树。 */
    private JsonNode postJson(String path, Object body) throws Exception {
        MvcResult result = mvc.perform(post(path)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode bindingBody(ObjectId project, ObjectId line, String ref) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("projectId", project.value());
        body.put("lineId", line.value());
        body.put("ref", ref);
        body.put("subdir", "");
        return body;
    }

    private JsonNode plan(ObjectId project, ObjectId line) throws Exception {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("projectId", project.value());
        body.put("lineId", line.value());
        return postJson(SyncController.PATH_PLAN, body);
    }

    private JsonNode apply(UUID runId, long baseRev, long expectedRev, long generation,
            String planToken, String localHead, JsonNode changes) throws Exception {
        return postJson(SyncController.PATH_APPLY,
                applyBody(runId, baseRev, expectedRev, generation, planToken, localHead, changes));
    }

    private ObjectNode applyBody(UUID runId, long baseRev, long expectedRev, long generation,
            String planToken, String localHead, JsonNode changes) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("projectId", projectId.value());
        body.put("lineId", lineId.value());
        body.put("runId", runId.toString());
        body.put("baseRev", baseRev);
        body.put("expectedRev", expectedRev);
        body.put("planToken", planToken);
        body.put("generation", generation);
        body.put("localHead", localHead);
        body.set("changes", changes);
        return body;
    }

    private JsonNode ack(UUID runId, String resultHead, long rev, Sha256Digest rootHash) throws Exception {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("projectId", projectId.value());
        body.put("lineId", lineId.value());
        body.put("runId", runId.toString());
        body.put("resultHead", resultHead);
        body.put("rev", rev);
        body.put("rootHash", rootHash.toHex());
        return postJson(SyncController.PATH_ACK, body);
    }

    private static com.fasterxml.jackson.databind.node.ArrayNode changes(JsonNode... items) {
        com.fasterxml.jackson.databind.node.ArrayNode array = MAPPER.createArrayNode();
        for (JsonNode item : items) {
            array.add(item);
        }
        return array;
    }

    private static ObjectNode upsertChange(ObjectNode flat) {
        ObjectNode change = MAPPER.createObjectNode();
        change.put("op", "upsert");
        change.set("object", flat);
        return change;
    }

    private static ObjectNode deleteChange(ObjectId id) {
        ObjectNode change = MAPPER.createObjectNode();
        change.put("op", "delete");
        change.put("id", id.value());
        return change;
    }

    // ------------------------------------------------------------------
    // 协议侧辅助：扁平对象、摘要、令牌与远端直调
    // ------------------------------------------------------------------

    /** 手工构建扁平 JSON（docs/01 §2：外层固定键与其余 payload 平铺同层）。 */
    private static ObjectNode operation(ObjectId id, String path, String summary) {
        ObjectNode flat = MAPPER.createObjectNode();
        flat.put("irVersion", 1);
        flat.put("id", id.value());
        flat.put("kind", ObjectKind.OPERATION.code());
        flat.putNull("parentId");
        flat.put("orderKey", ORDER_KEY);
        flat.put("protocol", "http");
        flat.putObject("contract").put("method", "GET").put("path", path);
        flat.putObject("manual").put("summary", summary);
        return flat;
    }

    private static Sha256Digest digestOf(ObjectNode flat) {
        return ObjectDigest.full(IrObjectMapper.fromFlat(flat));
    }

    /** 远端侧不经过同步端点：直接调版本存储（docs/01 §5 时序中的「网页侧」写入）。 */
    private ChangeResultView applyDirect(long expectedRev, ChangeOp op) {
        var result = revisionStore.apply(new ChangeCommand(projectId, lineId, ObjectId.newId(),
                UUID.randomUUID(), expectedRev,
                Sha256Digest.of(("remote-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)),
                java.util.List.of(op)));
        return new ChangeResultView(result.rev(), result.rootHash());
    }

    /**
     * 防漂移令牌按服务端同口径重算：sha256(绑定id十六进制 | baseRev | baseRootHex | R | generation)。
     * 绑定 id 从库中直读，此处为第 3 代。
     */
    private String tokenFor(long baseRev, String baseRootHex, long remoteRev) {
        String idHex = jdbc.queryForObject(
                "SELECT LOWER(HEX(id)) FROM sync_binding WHERE project_id = ? AND line_id = ?",
                String.class, projectId.toBytes(), lineId.toBytes());
        String material = idHex + "|" + baseRev + "|" + baseRootHex + "|" + remoteRev + "|3";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("重算防漂移令牌失败", e);
        }
    }

    /** UUID 按 BINARY(16) 大端存储，与 ObjectId.toBytes 的字节序一致。 */
    private static byte[] uuidBytes(UUID uuid) {
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }

    /** 版本存储直调结果视图。 */
    private record ChangeResultView(long rev, Sha256Digest rootHash) {
    }

    @Test
    @Order(8)
    void selectedBindingOwnsPlanApplyReplayAndAck() throws Exception {
        adminSession = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        projectId = ObjectId.newId();
        lineId = ObjectId.newId();
        seedProject(projectId);
        String a = postJson(SyncController.PATH_BINDINGS, bindingBody(projectId, lineId, REF_MAIN))
                .get("bindingId").asText();
        String b = postJson(SyncController.PATH_BINDINGS, bindingBody(projectId, lineId, "refs/heads/other"))
                .get("bindingId").asText();
        var context = MAPPER.createObjectNode().put("projectId", projectId.value()).put("lineId", lineId.value());
        conflict(SyncController.PATH_PLAN, context);
        context.put("bindingId", b);
        ObjectId parent = ObjectId.newId(), child = ObjectId.newId();
        var folder = MAPPER.createObjectNode().put("irVersion", 1).put("kind", "folder").put("name", "root")
                .put("orderKey", "a").putNull("parentId").put("id", parent.value());
        applyDirect(0, new ChangeOp.Upsert(IrObjectMapper.fromFlat(folder), null));
        var operation = operation(child, "/child", "child").put("parentId", parent.value());
        JsonNode plan = postJson(SyncController.PATH_PLAN, context);
        assertThat(plan.get("bindingId").asText()).isEqualTo(b);
        UUID run = UUID.randomUUID();
        var request = applyBody(run, 0, 1, 0, plan.get("planToken").asText(), LOCAL_HEAD_1,
                changes(upsertChange(operation))).put("bindingId", b);
        var applied = postJson(SyncController.PATH_APPLY, request);
        assertThat(applied.get("bindingId").asText()).isEqualTo(b);
        var ack = context.deepCopy().put("runId", run.toString()).put("rev", 2)
                .put("rootHash", applied.get("rootHash").asText()).put("resultHead", "b-2");
        conflict(SyncController.PATH_ACK, ack.deepCopy().put("bindingId", a));
        conflict(SyncController.PATH_ACK, ack.deepCopy().put("lineId", ObjectId.newId().value()));
        mvc.perform(patch(SyncController.PATH_BINDING, b).session(adminSession)
                .cookie(new Cookie(CSRF_COOKIE, adminCsrf)).header(CSRF_HEADER, adminCsrf)
                .contentType(MediaType.APPLICATION_JSON).content("{\"subdir\":\"moved\"}"))
                .andExpect(status().isConflict());
        assertThat(postJson(SyncController.PATH_ACK, ack).get("generation").asLong()).isOne();
        applyDirect(2, new ChangeOp.Delete(child, null));
        applyDirect(3, new ChangeOp.Delete(parent, null));
        var replay = postJson(SyncController.PATH_APPLY, request);
        assertThat(replay.get("replay").asBoolean()).isTrue();
        assertThat(replay.get("rev").asLong()).isEqualTo(2);
        assertThat(replay.get("rootHash")).isEqualTo(applied.get("rootHash"));
        assertThat(revisionStore.loadAll(projectId, lineId)).isEmpty();
        conflict(SyncController.PATH_APPLY, request.deepCopy().put("localHead", "changed"));
        for (int generation = 1; generation <= 2; generation++) {
            if (generation == 2) {
                mvc.perform(delete(SyncController.PATH_BINDING, a).session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf)).header(CSRF_HEADER, adminCsrf))
                        .andExpect(status().isOk());
                assertThat(plan(projectId, lineId).get("bindingId").asText()).isEqualTo(b);
            }
            var next = postJson(SyncController.PATH_PLAN, context);
            assertThat(next.get("bindingId").asText()).isEqualTo(b);
            UUID nextRun = UUID.randomUUID();
            var body = applyBody(nextRun, next.get("baseRev").asLong(), 4, generation,
                    next.get("planToken").asText(), "head", changes()).put("bindingId", b);
            var result = postJson(SyncController.PATH_APPLY, body);
            var advanced = postJson(SyncController.PATH_ACK, ack.put("runId", nextRun.toString()).put("rev", 4)
                    .put("rootHash", result.get("rootHash").asText()));
            assertThat(advanced.get("bindingId").asText()).isEqualTo(b);
            assertThat(advanced.get("generation").asLong()).isEqualTo(generation + 1);
        }
        assertThat(jdbc.queryForObject("SELECT generation FROM sync_binding WHERE id=?", Long.class,
                ObjectId.of(a).toBytes())).isZero();
        var old = postJson(SyncController.PATH_PLAN, context);
        mvc.perform(patch(SyncController.PATH_BINDING, b).session(adminSession)
                .cookie(new Cookie(CSRF_COOKIE, adminCsrf)).header(CSRF_HEADER, adminCsrf)
                .contentType(MediaType.APPLICATION_JSON).content("{\"subdir\":\"moved\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.generation").value(4));
        conflict(SyncController.PATH_APPLY, applyBody(UUID.randomUUID(), 0, 4, 4,
                old.get("planToken").asText(), "head", changes()).put("bindingId", b));
    }

    private void conflict(String path, Object body) throws Exception {
        mvc.perform(post(path).session(adminSession).cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                .header(CSRF_HEADER, adminCsrf).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body))).andExpect(status().isConflict());
    }

    @Test
    @Order(9)
    void archivedTargetsRejectSyncWithoutEvents() throws Exception {
        adminSession = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        for (boolean project : List.of(false, true)) {
            projectId = ObjectId.newId();
            lineId = ObjectId.newId();
            seedProject(projectId);
            postJson(SyncController.PATH_BINDINGS, bindingBody(projectId, lineId, REF_MAIN));
            revisionStore.createLine(projectId, lineId, "main");
            var plan = plan(projectId, lineId);
            jdbc.update(project ? "UPDATE project SET state='ARCHIVED' WHERE id=?"
                    : "UPDATE project_line SET archived_at=NOW() WHERE project_id=?", projectId.toBytes());
            conflict(SyncController.PATH_APPLY, applyBody(UUID.randomUUID(), 0, 0, 0,
                    plan.get("planToken").asText(), "head",
                    changes(upsertChange(operation(ObjectId.newId(), "/test", "test")))));
            assertThat(revisionStore.head(projectId, lineId).orElseThrow().rev()).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox WHERE project_id=?", Long.class,
                    projectId.toBytes())).isZero();
        }
    }
}
