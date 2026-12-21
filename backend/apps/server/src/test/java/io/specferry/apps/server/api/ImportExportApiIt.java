package io.specferry.apps.server.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.apps.server.auth.AuthController;
import io.specferry.apps.server.api.ProjectController;
import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.model.revision.StoredObject;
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
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import jakarta.servlet.http.Cookie;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * OpenAPI 导入导出端到端：登录（docs/04 §3）→ 导入 fixture（docs/03 §3）→ counts 校验 →
 * {@code RevisionStore.loadAll} 回读 → 导出文档与原档语义等价（paths/components/servers 关键断言）→
 * 同幂等键重放 → 只读用户导入 403（docs/04 §2.2）但导出放行。走真实 MySQL（Flyway V1–V3）。
 *
 * <p>需要真实 MySQL 时设置环境变量 {@code SF_IT_MYSQL_URL}（可选 {@code SF_IT_MYSQL_USER} /
 * {@code SF_IT_MYSQL_PASSWORD}）；未设置时整类跳过，默认构建不依赖数据库。播种口径与
 * {@code ChangeApiIt} 一致（固定 ID + ON DUPLICATE KEY），每个用例使用随机项目/协作线。
 */
@EnabledIfEnvironmentVariable(named = ImportExportApiIt.ENV_URL, matches = ".+")
@SpringBootTest(properties = "specferry.import.allow-legacy-unreviewed=true")
@AutoConfigureMockMvc
class ImportExportApiIt {

    static final String ENV_URL = "SF_IT_MYSQL_URL";
    private static final String ENV_USER = "SF_IT_MYSQL_USER";
    private static final String ENV_PASSWORD = "SF_IT_MYSQL_PASSWORD";

    private static final String CSRF_COOKIE = "XSRF-TOKEN";
    private static final String CSRF_HEADER = "X-XSRF-TOKEN";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 固定 UUID 让播种幂等（重复运行 IT 时行已存在即更新）。 */
    private static final UUID ADMIN_USER_ID = UUID.fromString("3c4d5e6f-0001-4c01-8c01-000000000001");
    private static final UUID VIEWER_USER_ID = UUID.fromString("3c4d5e6f-0002-4c02-8c02-000000000002");
    private static final UUID WORKSPACE_ID = UUID.fromString("3c4d5e6f-0003-4c03-8c03-000000000003");
    private static final UUID ADMIN_ROLE_ID = UUID.fromString("3c4d5e6f-0004-4c04-8c04-000000000004");
    private static final UUID VIEWER_ROLE_ID = UUID.fromString("3c4d5e6f-0005-4c05-8c05-000000000005");

    private static final String WORKSPACE_SLUG = "it-import-export-ws";
    private static final String ADMIN_USERNAME = "importer";
    private static final String ADMIN_PASSWORD = "it-import-admin-1";
    private static final String VIEWER_USERNAME = "viewer";
    private static final String VIEWER_PASSWORD = "it-import-viewer-1";

    /** 与 tooling/formats 的 get-order.json 同源（复制到本模块测试资源）。 */
    private static final String FIXTURE_RESOURCE = "/openapi/get-order.json";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    private RevisionStore revisionStore;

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
        // docs/04 §2：导入导出依赖 user_account/identity/workspace_member/role/role_action/role_binding
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_USER_ACCOUNT + "(id, display_name, state, created_at)"
                        + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                uuidBytes(ADMIN_USER_ID), ADMIN_USERNAME, AuthSchema.STATE_ACTIVE, LocalDateTime.now(ZoneOffset.UTC));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_USER_ACCOUNT + "(id, display_name, state, created_at)"
                        + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                uuidBytes(VIEWER_USER_ID), VIEWER_USERNAME, AuthSchema.STATE_ACTIVE, LocalDateTime.now(ZoneOffset.UTC));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_IDENTITY + "(user_id, issuer, subject, password_hash)"
                        + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE password_hash = VALUES(password_hash)",
                uuidBytes(ADMIN_USER_ID), IdentityProvider.LOCAL_ISSUER, ADMIN_USERNAME,
                passwordEncoder.encode(ADMIN_PASSWORD));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_IDENTITY + "(user_id, issuer, subject, password_hash)"
                        + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE password_hash = VALUES(password_hash)",
                uuidBytes(VIEWER_USER_ID), IdentityProvider.LOCAL_ISSUER, VIEWER_USERNAME,
                passwordEncoder.encode(VIEWER_PASSWORD));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_WORKSPACE + "(id, slug, state)"
                        + " VALUES (?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                uuidBytes(WORKSPACE_ID), WORKSPACE_SLUG, AuthSchema.STATE_ACTIVE);
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_WORKSPACE_MEMBER + "(workspace_id, user_id, state, joined_at)"
                        + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                uuidBytes(WORKSPACE_ID), uuidBytes(ADMIN_USER_ID), AuthSchema.STATE_ACTIVE,
                LocalDateTime.now(ZoneOffset.UTC));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_WORKSPACE_MEMBER + "(workspace_id, user_id, state, joined_at)"
                        + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                uuidBytes(WORKSPACE_ID), uuidBytes(VIEWER_USER_ID), AuthSchema.STATE_ACTIVE,
                LocalDateTime.now(ZoneOffset.UTC));
        // 管理员：全部动作；只读用户：仅 contract.read（docs/04 §2.1 只读访客）
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE + "(workspace_id, id, code, builtin)"
                        + " VALUES (?, ?, ?, TRUE) ON DUPLICATE KEY UPDATE code = VALUES(code)",
                uuidBytes(WORKSPACE_ID), uuidBytes(ADMIN_ROLE_ID), AuthSchema.ROLE_ADMIN);
        for (Action action : Action.values()) {
            jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE_ACTION + "(role_id, action) VALUES (?, ?)"
                    + " ON DUPLICATE KEY UPDATE action = VALUES(action)", uuidBytes(ADMIN_ROLE_ID), action.code());
        }
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE + "(workspace_id, id, code, builtin)"
                        + " VALUES (?, ?, ?, TRUE) ON DUPLICATE KEY UPDATE code = VALUES(code)",
                uuidBytes(WORKSPACE_ID), uuidBytes(VIEWER_ROLE_ID), "readonly");
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE_ACTION + "(role_id, action) VALUES (?, ?)"
                        + " ON DUPLICATE KEY UPDATE action = VALUES(action)",
                uuidBytes(VIEWER_ROLE_ID), Action.CONTRACT_READ.code());
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE_BINDING
                        + "(workspace_id, subject_type, subject_id, scope_type, scope_id, role_id, expires_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, NULL)"
                        + " ON DUPLICATE KEY UPDATE role_id = VALUES(role_id)",
                uuidBytes(WORKSPACE_ID), AuthSchema.SUBJECT_TYPE_USER, uuidBytes(ADMIN_USER_ID),
                AuthSchema.SCOPE_TYPE_WORKSPACE, uuidBytes(WORKSPACE_ID), uuidBytes(ADMIN_ROLE_ID));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE_BINDING
                        + "(workspace_id, subject_type, subject_id, scope_type, scope_id, role_id, expires_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, NULL)"
                        + " ON DUPLICATE KEY UPDATE role_id = VALUES(role_id)",
                uuidBytes(WORKSPACE_ID), AuthSchema.SUBJECT_TYPE_USER, uuidBytes(VIEWER_USER_ID),
                AuthSchema.SCOPE_TYPE_WORKSPACE, uuidBytes(WORKSPACE_ID), uuidBytes(VIEWER_ROLE_ID));
    }

    /** 在固定空间内登记目标项目行（RBAC 需要从 project 反查空间归属）。 */
    private void seedProject(ObjectId projectId) {
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_PROJECT + "(id, workspace_id, slug, state, owner_id)"
                        + " VALUES (?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                projectId.toBytes(), uuidBytes(WORKSPACE_ID),
                "it-p-" + UUID.randomUUID().toString().substring(0, 8),
                AuthSchema.STATE_ACTIVE, uuidBytes(ADMIN_USER_ID));
    }

    /** 真实登录（Argon2id）换取会话与 CSRF 令牌（docs/04 §3）。 */
    private LoginSession login(String username, String password) throws Exception {
        MvcResult result = mvc.perform(post(AuthController.PATH_LOGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        MockHttpSession session = (MockHttpSession) result.getRequest().getSession(false);
        assertThat(session).as("登录成功应创建 HttpSession").isNotNull();
        return new LoginSession(session, result.getResponse().getCookie(CSRF_COOKIE).getValue());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder reviewed(
            ObjectId project, String line, LoginSession admin, byte[] document) throws Exception {
        JsonNode plan = preview(project, line, admin, document);
        return post(ImportExportController.PATH_IMPORT, project.value(), line)
                .queryParam("expectedRev", plan.get("baseRev").asText())
                .queryParam("planToken", plan.get("planToken").asText());
    }

    private JsonNode preview(ObjectId project, String line, LoginSession admin, byte[] document) throws Exception {
        MvcResult preview = mvc.perform(post(ImportExportController.PATH_IMPORT_PREVIEW, project.value(), line)
                        .session(admin.session()).cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf()).contentType(MediaType.APPLICATION_JSON).content(document))
                .andExpect(status().isOk()).andReturn();
        return MAPPER.readTree(preview.getResponse().getContentAsByteArray());
    }

    @Test
    void reimportPreservesLocalFieldsAndPlacementUntilAContractFieldChanges() throws Exception {
        ObjectId project = ObjectId.newId(), line = ObjectId.newId();
        seedProject(project);
        LoginSession admin = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        byte[] initial = fixtureBytes();
        mvc.perform(importRequest(project, line, admin, initial, true, UUID.randomUUID()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.rev").value(1));
        StoredObject operation = revisionStore.loadAll(project, line).stream()
                .filter(o -> o.kind() == ObjectKind.OPERATION).findFirst().orElseThrow();
        assertThat(operation.parentId()).isNotNull();
        ObjectNode local = operation.payload().deepCopy();
        local.putObject("execution").put("authRef", "secret:fixture-reader").put("timeout", 1800);
        local.putObject("manual").put("description", "人工维护");
        local.putArray("examples").addObject().put("name", "人工示例");
        local.putArray("tests").addObject().put("name", "人工断言");
        local.put("localNote", "扩展字段");
        ((ObjectNode) local.get("contract")).put("x-local", true);
        editOperation(project, line, admin, operation.id(), null, "00009999", local);
        List<StoredObject> before = revisionStore.loadAll(project, line);
        JsonNode plan = preview(project, line.value(), admin, initial);
        assertThat(plan.path("baseRev").asLong()).isEqualTo(2);
        for (JsonNode change : plan.path("changes")) {
            assertThat(change.path("action").asText()).isEqualTo("keep");
            if ("operation".equals(change.path("kind").asText())) {
                assertThat(change.path("objectId").asText()).isEqualTo(operation.id().value());
                assertThat(change.path("fieldChanges").findValuesAsText("path"))
                        .containsExactlyInAnyOrder("/parentId", "/orderKey");
            }
        }
        mvc.perform(importRequest(project, line, admin, initial, true, UUID.randomUUID()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.rev").value(2))
                .andExpect(jsonPath("$.noop").value(true));
        assertThat(revisionStore.loadAll(project, line)).containsExactlyInAnyOrderElementsOf(before);

        JsonNode doc = MAPPER.readTree(initial);
        ((ObjectNode) doc.at("/paths/~1orders~1{id}/get/responses/200")).put("description", "新响应");
        byte[] updated = MAPPER.writeValueAsBytes(doc);
        var request = importRequest(project, line, admin, updated, true, UUID.randomUUID());
        mvc.perform(request).andExpect(status().isOk()).andExpect(jsonPath("$.rev").value(3));
        mvc.perform(request).andExpect(status().isOk()).andExpect(jsonPath("$.replay").value(true))
                .andExpect(jsonPath("$.rev").value(3));
        var expected = local.deepCopy();
        ((ObjectNode) expected.at("/contract/responses/200")).put("description", "新响应");
        StoredObject actual = revisionStore.loadByIds(project, line, java.util.Set.of(operation.id())).get(0);
        assertThat(actual.payload()).isEqualTo(expected);
        assertThat(actual.orderKey()).isEqualTo("00009999");
        assertThat(actual.parentId()).isNull();
        assertThat(revisionStore.loadAtRevision(project, line, 2)).containsExactlyInAnyOrderElementsOf(before);
    }

    @Test
    void reimportTracksOperationIdAndSecurityWithoutChangingObjectId() throws Exception {
        ObjectId project = ObjectId.newId(), line = ObjectId.newId();
        seedProject(project);
        LoginSession admin = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        JsonNode doc = MAPPER.readTree(fixtureBytes());
        var get = (ObjectNode) doc.at("/paths/~1orders~1{id}/get");
        get.put("operationId", "readOrder");
        get.putArray("security").addObject().putArray("bearerAuth");
        mvc.perform(importRequest(project, line, admin, MAPPER.writeValueAsBytes(doc), true, UUID.randomUUID()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.rev").value(1));
        StoredObject original = revisionStore.loadAll(project, line).stream()
                .filter(o -> o.kind() == ObjectKind.OPERATION).findFirst().orElseThrow();
        get.put("operationId", "getOrder");
        get.remove("security");
        byte[] updated = MAPPER.writeValueAsBytes(doc);
        JsonNode plan = preview(project, line.value(), admin, updated);
        assertThat(plan.path("changes").findValuesAsText("path"))
                .contains("/contract/operationId", "/contract/security");
        mvc.perform(importRequest(project, line, admin, updated, true, UUID.randomUUID()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.rev").value(2));
        var expected = original.payload().deepCopy();
        ((ObjectNode) expected.get("contract")).put("operationId", "getOrder").remove("security");
        assertThat(revisionStore.loadByIds(project, line, java.util.Set.of(original.id())).get(0).payload())
                .isEqualTo(expected);
        mvc.perform(importRequest(project, line, admin, updated, true, UUID.randomUUID()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.rev").value(2))
                .andExpect(jsonPath("$.noop").value(true));
    }

    private void editOperation(ObjectId project, ObjectId line, LoginSession admin, ObjectId id,
            ObjectId parent, String orderKey, ObjectNode payload) throws Exception {
        ObjectNode edit = MAPPER.createObjectNode().put("expectedRev", 1);
        edit.putArray("changes").addObject().put("op", "upsert").putObject("object")
                .put("irVersion", 1).put("kind", "operation").put("id", id.value())
                .put("parentId", parent == null ? null : parent.value()).put("orderKey", orderKey)
                .setAll(payload);
        mvc.perform(post(ChangeController.PATH, project.value(), line.value())
                        .session(admin.session()).cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf())
                        .header(ChangeController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content(MAPPER.writeValueAsBytes(edit)))
                .andExpect(status().isOk());
    }

    @Test
    void reimportRejectsRemovingAnInUseSecurityScheme() throws Exception {
        ObjectId project = ObjectId.newId(), line = ObjectId.newId();
        seedProject(project);
        LoginSession admin = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        var initial = fixtureBytes();
        mvc.perform(importRequest(project, line, admin, initial, true, UUID.randomUUID()))
                .andExpect(status().isOk());
        var operation = revisionStore.loadAll(project, line).stream()
                .filter(o -> o.kind() == ObjectKind.OPERATION).findFirst().orElseThrow();
        var edited = operation.payload().deepCopy();
        edited.putObject("execution").put("authRef", "bearerAuth");
        editOperation(project, line, admin, operation.id(), operation.parentId(), operation.orderKey(), edited);
        mvc.perform(importRequest(project, line, admin, initial, true, UUID.randomUUID()))
                .andExpect(status().isOk());
        var retained = revisionStore.loadByIds(project, line, java.util.Set.of(operation.id())).get(0);
        assertThat(retained.payload().at("/execution/authRef").asText()).isEqualTo("bearerAuth");

        var doc = (ObjectNode) MAPPER.readTree(initial);
        ((ObjectNode) doc.path("components")).remove("securitySchemes");
        doc.remove("security");
        byte[] changed = MAPPER.writeValueAsBytes(doc);
        var plan = preview(project, line.value(), admin, changed);
        assertThat(plan.at("/conflicts/0/reason").asText()).isEqualTo("AUTH_REF_INCOMPATIBLE");
        assertThat(plan.at("/conflicts/0/message").asText()).contains("/execution/authRef");
        mvc.perform(importRequest(project, line, admin, changed, true, UUID.randomUUID()))
                .andExpect(status().isUnprocessableEntity());
        assertThat(revisionStore.head(project, line).orElseThrow().rev()).isEqualTo(2);
    }

    @Test
    void reimportPreviewsRemovedAndIncompatiblePathsAndRejectsSwappedDocuments() throws Exception {
        ObjectId project = ObjectId.newId(), line = ObjectId.newId();
        seedProject(project);
        LoginSession admin = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        var initial = fixtureBytes();
        mvc.perform(importRequest(project, line, admin, initial, true, UUID.randomUUID()))
                .andExpect(status().isOk());
        var doc = MAPPER.readTree(initial);
        ((ObjectNode) doc.at("/paths/~1orders~1{id}/get/responses")).remove("404");
        ((ObjectNode) doc.at("/paths/~1orders~1{id}/get/responses/200/content/application~1json")).remove("schema");
        ((ObjectNode) doc.at("/components/schemas/OrderView/properties/id")).put("type", "integer");
        byte[] changed = MAPPER.writeValueAsBytes(doc);
        var plan = preview(project, line.value(), admin, changed);
        assertThat(plan.path("changes").findValuesAsText("path")).containsExactlyInAnyOrder(
                "/contract/responses/404", "/contract/responses/200/content/application~1json/schema",
                "/schema/properties/id/type");
        assertThat(plan.path("changes").findValuesAsText("reason"))
                .containsExactlyInAnyOrder("removed", "removed", "incompatible");
        mvc.perform(importRequest(project, line, admin, initial, true, UUID.randomUUID()).content(changed))
                .andExpect(status().isConflict());
        mvc.perform(importRequest(project, line, admin, changed, true, UUID.randomUUID()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.rev").value(2));
        List<StoredObject> after = revisionStore.loadAll(project, line);
        var operation = after.stream().filter(o -> o.kind() == ObjectKind.OPERATION).findFirst().orElseThrow();
        assertThat(operation.payload().at("/contract/responses/404").isMissingNode()).isTrue();
        var schema = after.stream().filter(o -> o.kind() == ObjectKind.SCHEMA).findFirst().orElseThrow();
        assertThat(schema.payload().at("/schema/properties/id/type").asText()).isEqualTo("integer");
    }

    @Test
    void importExportRoundTripWithIdempotentReplay() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        String lineId = ObjectId.newId().value();
        String idemKey = UUID.randomUUID().toString();
        byte[] fixture = fixtureBytes();
        LoginSession admin = login(ADMIN_USERNAME, ADMIN_PASSWORD);

        // 导入：counts 与损失报告
        mvc.perform(reviewed(projectId, lineId, admin, fixture)
                        .session(admin.session())
                        .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixture))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1))
                .andExpect(jsonPath("$.replay").value(false))
                .andExpect(jsonPath("$.counts.operations").value(1))
                .andExpect(jsonPath("$.counts.schemas").value(1))
                .andExpect(jsonPath("$.counts.folders").value(1))
                .andExpect(jsonPath("$.counts.hasSettings").value(true))
                .andExpect(jsonPath("$.losses").isArray());

        // 存储回读：loadAll 返回活动对象且 payload 已剥离外层五键
        List<StoredObject> stored = revisionStore.loadAll(projectId, ObjectId.of(lineId));
        assertThat(stored).hasSize(4);
        assertThat(stored).allSatisfy(object -> {
            assertThat(object.payload().has("irVersion")).isFalse();
            assertThat(object.payload().has("id")).isFalse();
            assertThat(object.payload().has("kind")).isFalse();
        });

        // 导出：与原档语义等价（paths/components/servers/info 关键断言）
        MvcResult export = mvc.perform(get(ImportExportController.PATH_EXPORT, projectId.value(), lineId)
                        .session(admin.session())
                        .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf()))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("Content-Disposition", containsString("openapi.json")))
                .andExpect(header().doesNotExist(ImportExportController.EXPORT_WARNINGS_HEADER))
                .andReturn();
        JsonNode document = MAPPER.readTree(
                export.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(document.path("openapi").asText()).isEqualTo("3.0.3");
        assertThat(document.path("info").path("title").asText()).isEqualTo("订单服务");
        assertThat(document.path("servers").get(0).path("url").asText()).isEqualTo("https://api.example.com/v1");
        JsonNode getOperation = document.path("paths").path("/orders/{id}").path("get");
        assertThat(getOperation.path("summary").asText()).isEqualTo("查询订单");
        assertThat(getOperation.path("tags").get(0).asText()).isEqualTo("orders");
        assertThat(document.path("components").path("schemas").path("OrderView").path("type").asText())
                .isEqualTo("object");
        assertThat(document.path("components").path("securitySchemes").path("bearerAuth").path("scheme").asText())
                .isEqualTo("bearer");

        // 同幂等键同文档重试：不增版，返回原 revision（docs/01 §4）
        mvc.perform(reviewed(projectId, lineId, admin, fixture)
                        .session(admin.session())
                        .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixture))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1))
                .andExpect(jsonPath("$.replay").value(true));
    }

    @Test
    void reimportWithNewKeyDoesNotDuplicateObjectsAndExportStaysOk() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        String lineId = ObjectId.newId().value();
        LoginSession admin = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        byte[] fixture = fixtureBytes();

        mvc.perform(reviewed(projectId, lineId, admin, fixture)
                        .session(admin.session())
                        .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixture))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1))
                .andExpect(jsonPath("$.noop").value(false));

        // 同文档新幂等键重导：稳定身份匹配后无变化，不增版且对象数不变
        mvc.perform(reviewed(projectId, lineId, admin, fixture)
                        .session(admin.session())
                        .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixture))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1))
                .andExpect(jsonPath("$.replay").value(false))
                .andExpect(jsonPath("$.noop").value(true));

        List<StoredObject> stored = revisionStore.loadAll(projectId, ObjectId.of(lineId));
        assertThat(stored).hasSize(4);
        assertThat(stored.stream().filter(object -> object.kind().code().equals("settings")).count()).isEqualTo(1);

        // 重复导入后仍可导出（settings 单例、无重复 folder/schema）
        mvc.perform(get(ImportExportController.PATH_EXPORT, projectId.value(), lineId)
                        .session(admin.session())
                        .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf()))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON));
    }

    @Test
    void previewPlanTokenGuardsStaleBaseAndDryRunDoesNotWrite() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        String lineId = ObjectId.newId().value();
        LoginSession admin = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        byte[] fixture = fixtureBytes();

        // dry-run 预览：不写库，返回基准 rev=0 与 planToken
        MvcResult preview0 = mvc.perform(post(ImportExportController.PATH_IMPORT_PREVIEW, projectId.value(), lineId)
                        .session(admin.session())
                        .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixture))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.baseRev").value(0))
                .andExpect(jsonPath("$.changes").isArray())
                .andReturn();
        JsonNode previewJson = MAPPER.readTree(preview0.getResponse().getContentAsString(StandardCharsets.UTF_8));
        String planToken = previewJson.get("planToken").asText();
        assertThat(planToken).hasSize(64);
        assertThat(revisionStore.loadAll(projectId, ObjectId.of(lineId))).isEmpty();

        // 按预览基准应用：expectedRev + planToken 匹配 → 成功
        mvc.perform(post(ImportExportController.PATH_IMPORT, projectId.value(), lineId)
                        .session(admin.session())
                        .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .queryParam("expectedRev", "0")
                        .queryParam("planToken", planToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixture))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1))
                .andExpect(jsonPath("$.noop").value(false));

        // 基准已推进：旧 expectedRev=0 再导入 → 409 EXPECTED_REV_MISMATCH
        mvc.perform(post(ImportExportController.PATH_IMPORT, projectId.value(), lineId)
                        .session(admin.session())
                        .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .queryParam("expectedRev", "0")
                        .queryParam("planToken", planToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixture))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.EXPECTED_REV_MISMATCH));
    }

    @Test
    void concurrentSameIdempotencyKeyImportReplaysAndDifferentDocumentConflicts() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        String lineId = ObjectId.newId().value();
        LoginSession admin = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        String idemKey = UUID.randomUUID().toString();
        byte[] fixture = fixtureBytes();
        java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<MvcResult> submit = () -> {
                ready.countDown();
                start.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return mvc.perform(reviewed(projectId, lineId, admin, fixture)
                                .session(admin.session())
                                .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                                .header(CSRF_HEADER, admin.csrf())
                                .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, idemKey)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(fixture))
                        .andReturn();
            };
            java.util.concurrent.Future<MvcResult> first = pool.submit(submit);
            java.util.concurrent.Future<MvcResult> second = pool.submit(submit);
            assertThat(ready.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<MvcResult> results = List.of(first.get(15, java.util.concurrent.TimeUnit.SECONDS),
                    second.get(15, java.util.concurrent.TimeUnit.SECONDS));
            List<Boolean> replays = new java.util.ArrayList<>();
            for (MvcResult result : results) {
                assertThat(result.getResponse().getStatus()).isEqualTo(200);
                JsonNode json = MAPPER.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
                assertThat(json.get("rev").asLong()).isEqualTo(1L);
                replays.add(json.get("replay").asBoolean());
            }
            assertThat(replays).containsExactlyInAnyOrder(false, true);
            Long headRev = jdbc.queryForObject(
                    "SELECT head_rev FROM project_line WHERE project_id = ? AND line_id = ?",
                    Long.class, projectId.toBytes(), ObjectId.of(lineId).toBytes());
            assertThat(headRev).isEqualTo(1L);

            // 同键异文档：409，不得覆盖或增版
            com.fasterxml.jackson.databind.node.ObjectNode changed =
                    (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(fixture);
            ((com.fasterxml.jackson.databind.node.ObjectNode) changed.path("paths").path("/orders/{id}").path("get")
                    .path("responses").path("200")).put("description", "同键异文档");
            mvc.perform(post(ImportExportController.PATH_IMPORT, projectId.value(), lineId).queryParam("expectedRev", "0").queryParam("planToken", "unused")
                            .session(admin.session())
                            .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                            .header(CSRF_HEADER, admin.csrf())
                            .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, idemKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsBytes(changed)))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(ApiError.IDEM_KEY_CONFLICT));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentFirstImportsOnFreshLineOneWinsAndOtherRejects() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        String lineId = ObjectId.newId().value();
        LoginSession admin = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        byte[] fixture = fixtureBytes();
        java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Integer> submit = () -> {
                ready.countDown();
                start.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return mvc.perform(reviewed(projectId, lineId, admin, fixture)
                                .session(admin.session())
                                .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                                .header(CSRF_HEADER, admin.csrf())
                                .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(fixture))
                        .andReturn().getResponse().getStatus();
            };
            java.util.concurrent.Future<Integer> first = pool.submit(submit);
            java.util.concurrent.Future<Integer> second = pool.submit(submit);
            assertThat(ready.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Integer> statuses = List.of(first.get(15, java.util.concurrent.TimeUnit.SECONDS),
                    second.get(15, java.util.concurrent.TimeUnit.SECONDS));
            assertThat(statuses).containsExactlyInAnyOrder(200, 409);
            Long headRev = jdbc.queryForObject(
                    "SELECT head_rev FROM project_line WHERE project_id = ? AND line_id = ?",
                    Long.class, projectId.toBytes(), ObjectId.of(lineId).toBytes());
            assertThat(headRev).isEqualTo(1L);
            List<StoredObject> stored = revisionStore.loadAll(projectId, ObjectId.of(lineId));
            assertThat(stored).hasSize(4);
            assertThat(stored.stream().filter(o -> o.kind().code().equals("settings")).count()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void differentDocumentSamePathUpdatesExistingOperationWithoutDuplicates() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        String lineId = ObjectId.newId().value();
        LoginSession admin = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        byte[] fixture = fixtureBytes();

        mvc.perform(reviewed(projectId, lineId, admin, fixture)
                        .session(admin.session())
                        .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixture))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1));

        com.fasterxml.jackson.databind.node.ObjectNode changed =
                (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(fixture);
        ((com.fasterxml.jackson.databind.node.ObjectNode) changed.path("paths").path("/orders/{id}").path("get")
                .path("responses").path("200")).put("description", "订单详情（新版）");
        ((com.fasterxml.jackson.databind.node.ObjectNode) changed.path("paths").path("/orders/{id}").path("get"))
                .put("summary", "查询订单（文档新值）");
        mvc.perform(reviewed(projectId, lineId, admin, MAPPER.writeValueAsBytes(changed))
                        .session(admin.session())
                        .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(MAPPER.writeValueAsBytes(changed)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(2))
                .andExpect(jsonPath("$.noop").value(false));

        List<StoredObject> stored = revisionStore.loadAll(projectId, ObjectId.of(lineId));
        assertThat(stored).hasSize(4);
        long operations = stored.stream().filter(o -> o.kind().code().equals("operation")).count();
        assertThat(operations).isEqualTo(1);
        StoredObject operation = stored.stream().filter(o -> o.kind().code().equals("operation"))
                .findFirst().orElseThrow();
        assertThat(operation.payload().path("contract").path("responses").path("200").path("description").asText())
                .isEqualTo("订单详情（新版）");
        // 既有 manual 人工说明按合并规则保留，不被导入覆盖
        assertThat(operation.payload().path("manual").path("summary").asText()).isEqualTo("查询订单");

        // 接受后 JSON/YAML 均可导出，且旧版本仍可查看
        mvc.perform(get(ImportExportController.PATH_EXPORT, projectId.value(), lineId)
                        .session(admin.session())
                        .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf())
                        .queryParam("format", "yaml"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/yaml"));
        mvc.perform(get(ProjectController.PATH_SNAPSHOT, projectId.value(), lineId)
                        .session(admin.session())
                        .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf())
                        .queryParam("rev", "1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("订单详情")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("订单详情（新版）"))));
    }

    @Test
    void malformedDocumentIs422MalformedRequest() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        LoginSession admin = login(ADMIN_USERNAME, ADMIN_PASSWORD);

        mvc.perform(post(ImportExportController.PATH_IMPORT, projectId.value(), ObjectId.newId().value())
                        .queryParam("expectedRev", "0").queryParam("planToken", "unused")
                        .session(admin.session())
                        .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"paths\": ".getBytes()))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.MALFORMED_REQUEST));
    }

    @Test
    void viewerIsDeniedImportButAllowedExport() throws Exception {
        ObjectId projectId = ObjectId.newId();
        seedProject(projectId);
        String lineId = ObjectId.newId().value();
        LoginSession admin = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        LoginSession viewer = login(VIEWER_USERNAME, VIEWER_PASSWORD);

        // 管理员先导入一份内容，只读用户才有可导出的对象
        mvc.perform(reviewed(projectId, lineId, admin, fixtureBytes())
                        .session(admin.session())
                        .cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                        .header(CSRF_HEADER, admin.csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixtureBytes()))
                .andExpect(status().isOk());

        // 只读用户缺 contract.write → 403（docs/04 §2.2）
        mvc.perform(post(ImportExportController.PATH_IMPORT, projectId.value(), lineId).queryParam("expectedRev", "0").queryParam("planToken", "unused")
                        .session(viewer.session())
                        .cookie(new Cookie(CSRF_COOKIE, viewer.csrf()))
                        .header(CSRF_HEADER, viewer.csrf())
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixtureBytes()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ApiError.FORBIDDEN));

        // RBAC 拒绝审计：action=contract.write（docs/04 §3）
        Long denials = jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + AuthSchema.TABLE_AUDIT_EVENT
                        + " WHERE action = ? AND decision = 'DENY' AND actor_id = ?",
                Long.class, Action.CONTRACT_WRITE.code(), uuidBytes(VIEWER_USER_ID));
        assertThat(denials == null ? 0L : denials).isGreaterThanOrEqualTo(1L);

        // 只读用户持有 contract.read → 导出放行
        mvc.perform(get(ImportExportController.PATH_EXPORT, projectId.value(), lineId)
                        .session(viewer.session())
                        .cookie(new Cookie(CSRF_COOKIE, viewer.csrf()))
                        .header(CSRF_HEADER, viewer.csrf()))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON));
    }

    /** 读取类路径上的导入 fixture。 */
    private static byte[] fixtureBytes() {
        try (var in = ImportExportApiIt.class.getResourceAsStream(FIXTURE_RESOURCE)) {
            assertThat(in).as("测试资源 %s 应存在", FIXTURE_RESOURCE).isNotNull();
            return in.readAllBytes();
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读取导入 fixture 失败", e);
        }
    }

    /** UUID 按 BINARY(16) 大端存储，与 ObjectId.toBytes 的字节序一致。 */
    private static byte[] uuidBytes(UUID uuid) {
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }

    /** 登录后会话与 CSRF 令牌的组合。 */
    private record LoginSession(MockHttpSession session, String csrf) {
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void concurrentManualEditCannotBeOverwrittenByImport(boolean withPreview) throws Exception {
        ObjectId project = ObjectId.newId(), line = ObjectId.newId();
        seedProject(project);
        LoginSession admin = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        byte[] initial = fixtureBytes();
        mvc.perform(importRequest(project, line, admin, initial, false, UUID.randomUUID()))
                .andExpect(status().isOk());
        StoredObject old = revisionStore.loadAll(project, line).stream()
                .filter(o -> o.kind().code().equals("operation")).findFirst().orElseThrow();
        var edited = old.payload().deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) edited.get("manual")).put("summary", "人工修订");
        var object = io.specferry.core.model.IrObject.of(old.kind(), old.id(), old.parentId(), old.orderKey(), edited);
        JsonNode doc = MAPPER.readTree(initial);
        ((com.fasterxml.jackson.databind.node.ObjectNode) doc.at("/paths/~1orders~1{id}/get/responses/200"))
                .put("description", "新契约");
        byte[] changed = MAPPER.writeValueAsBytes(doc);
        UUID key = UUID.randomUUID();
        var request = importRequest(project, line, admin, changed, withPreview, key);
        var loaded = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        org.mockito.Mockito.doAnswer(call -> {
            Object result = call.callRealMethod();
            loaded.countDown();
            assertThat(resume.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            return result;
        }).when(revisionStore).loadAtRevision(project, line, 1L);
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var importing = pool.submit(() -> mvc.perform(request).andReturn());
            assertThat(loaded.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            revisionStore.apply(new io.specferry.core.model.revision.ChangeCommand(project, line,
                    ObjectId.fromBytes(uuidBytes(ADMIN_USER_ID)), UUID.randomUUID(), 1,
                    io.specferry.core.model.Sha256Digest.of(new byte[]{1}),
                    List.of(new io.specferry.core.model.revision.ChangeOp.Upsert(object, null))));
            resume.countDown();
            assertThat(importing.get(15, java.util.concurrent.TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(409);
        } finally {
            resume.countDown();
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox WHERE project_id=?", Long.class,
                project.toBytes())).isEqualTo(2);
        var retry = importRequest(project, line, admin, changed, true, key);
        mvc.perform(retry).andExpect(status().isOk()).andExpect(jsonPath("$.rev").value(3));
        mvc.perform(retry).andExpect(status().isOk()).andExpect(jsonPath("$.replay").value(true))
                .andExpect(jsonPath("$.rev").value(3));
        var result = revisionStore.loadByIds(project, line, java.util.Set.of(old.id())).get(0).payload();
        assertThat(result.at("/manual/summary").asText()).isEqualTo("人工修订");
        assertThat(result.at("/contract/responses/200/description").asText()).isEqualTo("新契约");
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder importRequest(
            ObjectId project, ObjectId line, LoginSession admin, byte[] bytes, boolean preview, UUID key)
            throws Exception {
        return (preview ? reviewed(project, line.value(), admin, bytes)
                : post(ImportExportController.PATH_IMPORT, project.value(), line.value()))
                .session(admin.session()).cookie(new Cookie(CSRF_COOKIE, admin.csrf()))
                .header(CSRF_HEADER, admin.csrf()).header(ImportExportController.IDEMPOTENCY_KEY_HEADER, key.toString())
                .contentType(MediaType.APPLICATION_JSON).content(bytes);
    }

    @Test
    void archivedImportRejectsNewWritesAndReplaysReceipts() throws Exception {
        LoginSession admin = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        for (boolean archiveProject : List.of(false, true)) {
            ObjectId project = ObjectId.newId(), line = ObjectId.newId();
            seedProject(project);
            UUID key = UUID.randomUUID();
            mvc.perform(importRequest(project, line, admin, fixtureBytes(), false, key)).andExpect(status().isOk());
            jdbc.update(archiveProject ? "UPDATE project SET archived_at=NOW() WHERE id=?"
                    : "UPDATE project_line SET archived_at=NOW() WHERE project_id=?", project.toBytes());
            mvc.perform(importRequest(project, line, admin, fixtureBytes(), false, UUID.randomUUID()))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code")
                            .value(archiveProject ? "PROJECT_ARCHIVED" : "LINE_ARCHIVED"));
            mvc.perform(importRequest(project, line, admin, fixtureBytes(), false, key))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.replay").value(true));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox WHERE project_id=?", Long.class,
                    project.toBytes())).isOne();
        }
    }
}
