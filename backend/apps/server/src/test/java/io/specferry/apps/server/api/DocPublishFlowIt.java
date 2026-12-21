package io.specferry.apps.server.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.apps.server.auth.AuthController;
import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.apps.server.docs.DocBuildWorker;
import io.specferry.apps.server.docs.DocReleaseLayout;
import io.specferry.core.model.IrObjectMapper;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.doc.DocConflictException;
import io.specferry.core.model.doc.DocRelease;
import io.specferry.core.model.doc.DocStore;
import io.specferry.core.model.revision.ChangeCommand;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.policy.Action;
import io.specferry.core.policy.IdentityProvider;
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

import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import jakarta.servlet.http.Cookie;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 文档发布端到端（docs/03 §4.2 发布事务）：建站（成员站）→ 造 3 个 revision → 发布 rev=3 →
 * worker 构建（READY + 切站 + manifest + release_resource）→ content / index.html → 发布 rev=2
 * 旧版本 → 回滚回 rev=3 → 非 READY 回滚与 lock_version 冲突 409 → 未就绪站点 409 RELEASE_NOT_READY。
 * 走真实 MySQL（Flyway V1–V5）。
 *
 * <p>需要环境变量 {@code SF_IT_MYSQL_URL}（可选 {@code SF_IT_MYSQL_USER} /
 * {@code SF_IT_MYSQL_PASSWORD}）；未设置时整类跳过，默认构建不依赖数据库。
 * {@code specferry.data-dir} 指向独立临时目录（worker 写产物文件），播种口径与 {@code SyncFlowIt}
 * 一致。构建 worker 的调度间隔在测试里拉长到 1 小时，产物构建一律直调 {@code pollOnce()}，
 * 避免调度器与断言竞态。
 */
@EnabledIfEnvironmentVariable(named = DocPublishFlowIt.ENV_URL, matches = ".+")
@SpringBootTest
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DocPublishFlowIt {

    static final String ENV_URL = "SF_IT_MYSQL_URL";
    private static final String ENV_USER = "SF_IT_MYSQL_USER";
    private static final String ENV_PASSWORD = "SF_IT_MYSQL_PASSWORD";

    private static final String CSRF_COOKIE = "XSRF-TOKEN";
    private static final String CSRF_HEADER = "X-XSRF-TOKEN";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 固定 UUID 让播种幂等（重复运行 IT 时行已存在即更新）。 */
    private static final UUID ADMIN_USER_ID = UUID.fromString("7d0c8091-0001-4e01-8e01-000000000001");
    private static final UUID WORKSPACE_ID = UUID.fromString("7d0c8091-0002-4e02-8e02-000000000002");
    private static final UUID ADMIN_ROLE_ID = UUID.fromString("7d0c8091-0003-4e03-8e03-000000000003");

    private static final String WORKSPACE_SLUG = "it-doc-ws";
    private static final String ADMIN_USERNAME = "publisher";
    private static final String ADMIN_PASSWORD = "it-doc-admin-1";

    private static final String SITE_SLUG = "team-docs";
    private static final String AUDIENCE_MEMBERS = "MEMBERS";

    /** 文档正文与标题（rev 演进可断言）。 */
    private static final String DOC1_TITLE_V1 = "快速开始";
    private static final String DOC1_TITLE_V2 = "接入指南";
    private static final String DOC2_TITLE = "发布清单";
    private static final String DOC_BODY = "# 使用说明\n\n正文内容。";

    /** worker 产物数据目录：独立临时目录，避免污染运行目录。 */
    private static final Path DATA_DIR = createDataDir();

    /** 用例间共享的生命周期状态（按 @Order 串联）。 */
    private static MockHttpSession adminSession;
    private static String adminCsrf;
    private static ObjectId projectId;
    private static ObjectId lineId;
    private static ObjectId siteId;
    private static ObjectId releaseId3;
    private static ObjectId doc1Id;
    private static ObjectId doc2Id;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private RevisionStore revisionStore;

    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    private DocStore docStore;

    @Autowired
    private DocBuildWorker worker;

    @Autowired
    private ObjectMapper objectMapper;

    private static Path createDataDir() {
        try {
            return Files.createTempDirectory("specferry-doc-it");
        } catch (java.io.IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 数据源与数据目录注入；构建轮询间隔拉长到 1 小时（构建一律直调 pollOnce）。 */
    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",
                () -> env(ENV_URL, "jdbc:mysql://127.0.0.1:3306/none?connectTimeout=1000"));
        registry.add("spring.datasource.username", () -> env(ENV_USER, "none"));
        registry.add("spring.datasource.password", () -> env(ENV_PASSWORD, "none"));
        registry.add("specferry.data-dir", () -> DATA_DIR.toString());
        registry.add("specferry.docs.build-poll-delay-ms", () -> "3600000");
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    @BeforeEach
    void seedAuthData() {
        // 关闭后台调度轮询，构建由测试显式 pollOnce() 触发，避免与人工认领/租约断言竞态
        worker.setSchedulerEnabled(false);
        // docs/04 §2：发布端点经 DOCS_PUBLISH 授权、成员查看经 CONTRACT_READ，播种管理员绑定全部动作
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
        if (projectId != null) {
            seedProject(projectId);
        }
    }

    /** 在固定空间内登记目标项目行（RBAC 需要从 project 反查空间归属）。 */
    private void seedProject(ObjectId id) {
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_PROJECT + "(id, workspace_id, slug, state, owner_id)"
                        + " VALUES (?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                id.toBytes(), uuidBytes(WORKSPACE_ID), "it-doc-" + id.value().substring(0, 8),
                AuthSchema.STATE_ACTIVE, uuidBytes(ADMIN_USER_ID));
    }

    // ------------------------------------------------------------------
    // 场景 1：登录 → 建站（成员站）→ 受众白名单 → 造 3 个 revision
    // ------------------------------------------------------------------

    @Test
    @Order(1)
    void createSiteAndSeedThreeRevisions() throws Exception {
        adminSession = login(ADMIN_USERNAME, ADMIN_PASSWORD);
        projectId = ObjectId.newId();
        seedProject(projectId);
        lineId = ObjectId.newId();

        // 建站：P0 成员站，lock_version 从 0 起、无当前发布
        JsonNode site = postJson(DocController.PATH_PROJECT_SITES, projectId.value(),
                "{\"slug\":\"" + SITE_SLUG + "\",\"audience\":\"" + AUDIENCE_MEMBERS + "\"}");
        assertThat(site.get("siteId").asText()).isNotBlank();
        assertThat(site.get("projectId").asText()).isEqualTo(projectId.value());
        assertThat(site.get("slug").asText()).isEqualTo(SITE_SLUG);
        assertThat(site.get("audience").asText()).isEqualTo(AUDIENCE_MEMBERS);
        assertThat(site.get("currentReleaseId").isNull()).isTrue();
        assertThat(site.get("lockVersion").asLong()).isZero();
        siteId = ObjectId.of(site.get("siteId").asText());

        // 受众白名单：非 MEMBERS 一律 422
        mvc.perform(post(DocController.PATH_PROJECT_SITES, projectId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"other\",\"audience\":\"PUBLIC\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("audience"));

        // 站点列表
        mvc.perform(get(DocController.PATH_PROJECT_SITES, projectId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].siteId").value(siteId.value()));

        // 版本存储直造 3 个 revision（docs/01 §4 唯一写入口）：
        // rev1 建文档 1（快速开始）；rev2 改标题（接入指南）；rev3 新增文档 2（发布清单）
        doc1Id = ObjectId.newId();
        doc2Id = ObjectId.newId();
        long rev1 = applyDirect(0L, upsert(document(doc1Id, DOC1_TITLE_V1))).rev();
        long rev2 = applyDirect(rev1, upsert(document(doc1Id, DOC1_TITLE_V2))).rev();
        long rev3 = applyDirect(rev2, upsert(document(doc2Id, DOC2_TITLE))).rev();
        assertThat(rev1).isEqualTo(1L);
        assertThat(rev2).isEqualTo(2L);
        assertThat(rev3).isEqualTo(3L);
    }

    // ------------------------------------------------------------------
    // 场景 2：发布 rev=3 → worker 构建 READY + 切站 → content / index.html / manifest
    // ------------------------------------------------------------------

    @Test
    @Order(2)
    void publishRevThreeAndWorkerMakesItReady() throws Exception {
        JsonNode release = postJson(DocController.PATH_RELEASES, siteId.value(),
                "{\"projectId\":\"" + projectId.value() + "\",\"lineId\":\"" + lineId.value()
                        + "\",\"rev\":3,\"expectedSiteVersion\":0}");
        assertThat(release.get("state").asText()).isEqualTo("QUEUED");
        assertThat(release.get("rev").asLong()).isEqualTo(3L);
        assertThat(release.get("manifestHash").isNull()).isTrue();
        releaseId3 = ObjectId.of(release.get("releaseId").asText());

        // CAS 生效：站点 lock_version 已 +1
        JsonNode detail = getJson(DocController.PATH_SITE, siteId.value());
        assertThat(detail.get("site").get("lockVersion").asLong()).isEqualTo(1L);
        assertThat(detail.get("site").get("currentReleaseId").isNull()).isTrue();
        assertThat(detail.get("releases").size()).isEqualTo(1);

        // worker 构建直调（调度间隔已拉长到 1 小时）
        assertThat(worker.pollOnce()).isEqualTo(1);

        // READY + manifestHash 回填 + 切站
        JsonNode ready = getJson(DocController.PATH_SITE, siteId.value());
        assertThat(ready.get("site").get("currentReleaseId").asText()).isEqualTo(releaseId3.value());
        assertThat(ready.get("site").get("lockVersion").asLong()).isEqualTo(2L);
        JsonNode releaseView = ready.get("releases").get(0);
        assertThat(releaseView.get("state").asText()).isEqualTo("READY");
        assertThat(releaseView.get("manifestHash").asText()).hasSize(64);
        assertThat(releaseView.get("error").isNull()).isTrue();

        // content：doc.json 原文含 sections 与 sourceRev=3（两个文档节，rev3 新增文档在列）
        JsonNode docJson = getContentJson();
        assertThat(docJson.get("sourceRev").asText()).isEqualTo("3");
        assertThat(docJson.get("sections").size()).isEqualTo(2);
        assertThat(sectionTitles(docJson)).containsExactlyInAnyOrder(DOC1_TITLE_V2, DOC2_TITLE);
        assertThat(docJson.get("title").asText()).isEqualTo(SITE_SLUG);

        // index.html：整页 HTML
        mvc.perform(get(DocController.PATH_INDEX_HTML, siteId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("<!DOCTYPE html>")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString(DOC1_TITLE_V2)));

        // manifest.json 存在且记录了产物文件清单（路径排序）
        Path releaseDir = DocReleaseLayout.artifactDirectory(DATA_DIR.toString(), releaseId3,
                docStore.findRelease(releaseId3).orElseThrow().artifactId());
        String manifest = Files.readString(releaseDir.resolve(DocReleaseLayout.FILE_MANIFEST_JSON),
                StandardCharsets.UTF_8);
        assertThat(manifest).contains("{\"path\":\"doc.json\",\"sha256\":");
        assertThat(manifest).contains("{\"path\":\"index.html\",\"sha256\":");
        assertThat(manifest.indexOf("doc.json")).isLessThan(manifest.indexOf("index.html"));

        // release_resource：worker 登记了本次参与对象（rev3 的两个文档）
        Integer resources = jdbc.queryForObject(
                "SELECT COUNT(*) FROM release_resource WHERE release_id = ?",
                Integer.class, releaseId3.toBytes());
        assertThat(resources).isEqualTo(2);
    }

    // ------------------------------------------------------------------
    // 场景 3：发布 rev=2 旧版本 → 回滚回 rev=3
    // ------------------------------------------------------------------

    @Test
    @Order(3)
    void publishOldRevisionAndRollbackForward() throws Exception {
        JsonNode release = postJson(DocController.PATH_RELEASES, siteId.value(),
                "{\"projectId\":\"" + projectId.value() + "\",\"lineId\":\"" + lineId.value()
                        + "\",\"rev\":2,\"expectedSiteVersion\":2}");
        assertThat(release.get("state").asText()).isEqualTo("QUEUED");
        assertThat(worker.pollOnce()).isEqualTo(1);

        // content 反映旧版本：sourceRev=2，只有 rev2 时的一个文档节
        JsonNode docJson = getContentJson();
        assertThat(docJson.get("sourceRev").asText()).isEqualTo("2");
        assertThat(docJson.get("sections").size()).isEqualTo(1);
        assertThat(sectionTitles(docJson)).containsExactly(DOC1_TITLE_V2);

        // 回滚回 rev=3 的发布（READY），CAS 后 lock_version 再 +1（当前为 4）
        JsonNode site = postJson(DocController.PATH_ROLLBACK, siteId.value(),
                "{\"releaseId\":\"" + releaseId3.value() + "\",\"expectedSiteVersion\":4}");
        assertThat(site.get("currentReleaseId").asText()).isEqualTo(releaseId3.value());
        assertThat(site.get("lockVersion").asLong()).isEqualTo(5L);

        // content 反映回滚后的 rev=3 内容
        JsonNode rolled = getContentJson();
        assertThat(rolled.get("sourceRev").asText()).isEqualTo("3");
        assertThat(rolled.get("sections").size()).isEqualTo(2);
    }

    // ------------------------------------------------------------------
    // 场景 4：并发与状态机冲突（409）、未就绪站点（409 RELEASE_NOT_READY）、404
    // ------------------------------------------------------------------

    @Test
    @Order(4)
    void conflictsNotReadyAndNotFound() throws Exception {
        // lock_version 冲突（HTTP）：回滚用过期站点版本 → 409 DOC_CONFLICT
        mvc.perform(post(DocController.PATH_ROLLBACK, siteId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"releaseId\":\"" + releaseId3.value() + "\",\"expectedSiteVersion\":0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.DOC_CONFLICT));

        // lock_version 冲突（存储直调）：保持 IllegalStateException 契约
        assertThatThrownBy(() -> docStore.rollback(siteId, releaseId3, 0L))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> docStore.createRelease(siteId, projectId, lineId, 3L,
                AUDIENCE_MEMBERS, ObjectId.newId(), 0L))
                .isInstanceOf(IllegalStateException.class);

        // 非 READY 回滚：新建 QUEUED 发布（不构建）后回滚 → 409
        JsonNode queued = postJson(DocController.PATH_RELEASES, siteId.value(),
                "{\"projectId\":\"" + projectId.value() + "\",\"lineId\":\"" + lineId.value()
                        + "\",\"rev\":3,\"expectedSiteVersion\":5}");
        ObjectId queuedId = ObjectId.of(queued.get("releaseId").asText());
        assertThat(queued.get("state").asText()).isEqualTo("QUEUED");
        mvc.perform(post(DocController.PATH_ROLLBACK, siteId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"releaseId\":\"" + queuedId.value() + "\",\"expectedSiteVersion\":6}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.DOC_CONFLICT));

        // 未就绪站点：另一站点从未发布 → content 409 RELEASE_NOT_READY
        JsonNode fresh = postJson(DocController.PATH_PROJECT_SITES, projectId.value(),
                "{\"slug\":\"fresh-docs\",\"audience\":\"" + AUDIENCE_MEMBERS + "\"}");
        ObjectId freshSiteId = ObjectId.of(fresh.get("siteId").asText());
        mvc.perform(get(DocController.PATH_CONTENT, freshSiteId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.RELEASE_NOT_READY));

        // 未知站点：404
        mvc.perform(get(DocController.PATH_SITE, ObjectId.newId().value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ApiError.NOT_FOUND));
    }

    // ------------------------------------------------------------------
    // 场景 5：发布校验、幂等、乱序构建、回滚竞态与租约回收（P0-03/P0-04/P0-05/P1-08/P2-08）
    // ------------------------------------------------------------------

    @Test
    @Order(5)
    void releaseValidationIdempotencyRaceAndLeaseRecovery() throws Exception {
        // 清理前序用例/上次运行遗留的 QUEUED/BUILDING 发布，避免全局认领顺序干扰本场景断言
        jdbc.update("UPDATE doc_release SET state = 'FAILED', error = 'test cleanup'"
                + " WHERE state IN ('QUEUED', 'BUILDING')");

        JsonNode raceSite = postJson(DocController.PATH_PROJECT_SITES, projectId.value(),
                "{\"slug\":\"race-docs\",\"audience\":\"" + AUDIENCE_MEMBERS + "\"}");
        ObjectId raceSiteId = ObjectId.of(raceSite.get("siteId").asText());
        String rev3Root = revisionStore.rootAtRevision(projectId, lineId, 3L).orElseThrow().toHex();

        // P0-03：不存在的 revision / 不存在的协作线 / 错误 expectedRootHash 都拒绝，且不推进站点版本
        mvc.perform(post(DocController.PATH_RELEASES, raceSiteId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":\"" + projectId.value() + "\",\"lineId\":\"" + lineId.value()
                                + "\",\"rev\":99,\"expectedSiteVersion\":0}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED));
        mvc.perform(post(DocController.PATH_RELEASES, raceSiteId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":\"" + projectId.value() + "\",\"lineId\":\"" + ObjectId.newId().value()
                                + "\",\"rev\":3,\"expectedSiteVersion\":0}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED));
        mvc.perform(post(DocController.PATH_RELEASES, raceSiteId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":\"" + projectId.value() + "\",\"lineId\":\"" + lineId.value()
                                + "\",\"rev\":3,\"expectedSiteVersion\":0,\"expectedRootHash\":\"" + "0".repeat(64) + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.DOC_CONFLICT));
        JsonNode unchanged = getJson(DocController.PATH_SITE, raceSiteId.value());
        assertThat(unchanged.get("site").get("lockVersion").asLong()).isZero();
        assertThat(unchanged.get("releases").size()).isZero();

        // P1-08：建发布幂等（同键同体返回原发布，同键异体 409），且只推进一次 lock_version
        String releaseKey = UUID.randomUUID().toString();
        String releaseBody = "{\"projectId\":\"" + projectId.value() + "\",\"lineId\":\"" + lineId.value()
                + "\",\"rev\":3,\"expectedSiteVersion\":0,\"expectedRootHash\":\"" + rev3Root + "\"}";
        MvcResult firstRelease = mvc.perform(post(DocController.PATH_RELEASES, raceSiteId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .header("Idempotency-Key", releaseKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(releaseBody))
                .andExpect(status().isOk())
                .andReturn();
        ObjectId releaseA = ObjectId.of(objectMapper.readTree(
                firstRelease.getResponse().getContentAsString(StandardCharsets.UTF_8)).get("releaseId").asText());
        MvcResult replayRelease = mvc.perform(post(DocController.PATH_RELEASES, raceSiteId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .header("Idempotency-Key", releaseKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(releaseBody))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(replayRelease.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("releaseId").asText()).isEqualTo(releaseA.value());
        mvc.perform(post(DocController.PATH_RELEASES, raceSiteId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .header("Idempotency-Key", releaseKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":\"" + projectId.value() + "\",\"lineId\":\"" + lineId.value()
                                + "\",\"rev\":2,\"expectedSiteVersion\":0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.DOC_CONFLICT));
        JsonNode afterReplay = getJson(DocController.PATH_SITE, raceSiteId.value());
        assertThat(afterReplay.get("site").get("lockVersion").asLong()).isEqualTo(1L);
        assertThat(afterReplay.get("releases").size()).isEqualTo(1);

        // P0-04：入队更新的发布 B 后，旧发布 A 的迟到构建只能 READY，不能覆盖站点目标
        JsonNode releaseBView = postJson(DocController.PATH_RELEASES, raceSiteId.value(),
                "{\"projectId\":\"" + projectId.value() + "\",\"lineId\":\"" + lineId.value()
                        + "\",\"rev\":2,\"expectedSiteVersion\":1}");
        ObjectId releaseB = ObjectId.of(releaseBView.get("releaseId").asText());
        DocRelease claimedA = docStore.claimNext("worker-a", 60L).orElseThrow();
        assertThat(claimedA.releaseId()).isEqualTo(releaseA);
        assertThat(claimedA.buildAttempt()).isEqualTo(1);
        DocRelease finishedA = docStore.finishBuild(releaseA, Sha256Digest.of("manifest-a".getBytes(StandardCharsets.UTF_8)),
                true, null, "worker-a", claimedA.buildAttempt());
        assertThat(finishedA.state().name()).isEqualTo("READY");
        assertThat(finishedA.notDeployedReason()).isNotBlank();
        assertThat(docStore.findSite(raceSiteId).orElseThrow().currentReleaseId()).isNull();
        // 同任务重复回填必须拒绝（终态/租约守卫），不得重复推进站点或覆盖结果
        assertThatThrownBy(() -> docStore.finishBuild(releaseA,
                Sha256Digest.of("manifest-a-again".getBytes(StandardCharsets.UTF_8)),
                true, null, "worker-a", claimedA.buildAttempt()))
                .isInstanceOf(DocConflictException.class);
        assertThat(docStore.findSite(raceSiteId).orElseThrow().currentReleaseId()).isNull();

        // 通过真实 worker 构建 B，产出可用于后续回滚完整性校验的 manifest 与文件
        assertThat(worker.pollOnce()).isEqualTo(1);
        JsonNode siteAfterB = getJson(DocController.PATH_SITE, raceSiteId.value());
        assertThat(siteAfterB.get("site").get("currentReleaseId").asText()).isEqualTo(releaseB.value());
        assertThat(siteAfterB.get("site").get("lockVersion").asLong()).isEqualTo(3L);

        // P0-04：构建中回滚到 B 后，迟到构建 C 不能撤销回滚
        JsonNode releaseCView = postJson(DocController.PATH_RELEASES, raceSiteId.value(),
                "{\"projectId\":\"" + projectId.value() + "\",\"lineId\":\"" + lineId.value()
                        + "\",\"rev\":3,\"expectedSiteVersion\":3}");
        ObjectId releaseC = ObjectId.of(releaseCView.get("releaseId").asText());
        DocRelease claimedC = docStore.claimNext("worker-c", 60L).orElseThrow();
        assertThat(claimedC.releaseId()).isEqualTo(releaseC);
        JsonNode rolledBack = postJson(DocController.PATH_ROLLBACK, raceSiteId.value(),
                "{\"releaseId\":\"" + releaseB.value() + "\",\"expectedSiteVersion\":4}");
        assertThat(rolledBack.get("currentReleaseId").asText()).isEqualTo(releaseB.value());
        assertThat(rolledBack.get("lockVersion").asLong()).isEqualTo(5L);
        DocRelease finishedC = docStore.finishBuild(releaseC, Sha256Digest.of("manifest-c".getBytes(StandardCharsets.UTF_8)),
                true, null, "worker-c", claimedC.buildAttempt());
        assertThat(finishedC.notDeployedReason()).isNotBlank();
        assertThat(docStore.findSite(raceSiteId).orElseThrow().currentReleaseId()).isEqualTo(releaseB);

        // P0-05：租约过期回收 + 旧 worker 迟到结果被拒绝
        JsonNode releaseDView = postJson(DocController.PATH_RELEASES, raceSiteId.value(),
                "{\"projectId\":\"" + projectId.value() + "\",\"lineId\":\"" + lineId.value()
                        + "\",\"rev\":2,\"expectedSiteVersion\":5}");
        ObjectId releaseD = ObjectId.of(releaseDView.get("releaseId").asText());
        verifyTakeover(raceSiteId, releaseD);

        // P0-05 运维入口：人工取消 QUEUED 发布，再人工重试（重置尝试次数并重新入队）
        JsonNode releaseEView = postJson(DocController.PATH_RELEASES, raceSiteId.value(),
                "{\"projectId\":\"" + projectId.value() + "\",\"lineId\":\"" + lineId.value()
                        + "\",\"rev\":3,\"expectedSiteVersion\":7}");
        ObjectId releaseE = ObjectId.of(releaseEView.get("releaseId").asText());
        mvc.perform(post(DocController.PATH_RELEASE_CANCEL, raceSiteId.value(), releaseE.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedSiteVersion\":8}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("FAILED"))
                .andExpect(jsonPath("$.error").value("人工取消"));
        mvc.perform(post(DocController.PATH_RELEASE_RETRY, raceSiteId.value(), releaseE.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedSiteVersion\":9}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("QUEUED"))
                .andExpect(jsonPath("$.buildAttempt").value(0));
        JsonNode siteAfterRetry = getJson(DocController.PATH_SITE, raceSiteId.value());
        assertThat(siteAfterRetry.get("site").get("lockVersion").asLong()).isEqualTo(10L);

        // P2-06：构建失败未达上限时退避回 QUEUED，不阻塞其他站点；达到上限转 FAILED
        DocRelease claimedE = docStore.claimNext("worker-e", 60L).orElseThrow();
        assertThat(claimedE.releaseId()).isEqualTo(releaseE);
        assertThat(claimedE.buildAttempt()).isEqualTo(1);
        DocRelease failedOnce = docStore.finishBuild(releaseE, null, false, "boom-1", "worker-e", 1);
        assertThat(failedOnce.state().name()).isEqualTo("QUEUED");
        assertThat(docStore.claimNext("worker-e2", 60L)).isEmpty();
        jdbc.update("UPDATE doc_release SET next_build_at = ? WHERE release_id = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1), releaseE.toBytes());
        DocRelease second = docStore.claimNext("worker-e2", 60L).orElseThrow();
        assertThat(second.releaseId()).isEqualTo(releaseE);
        assertThat(second.buildAttempt()).isEqualTo(2);
        assertThat(docStore.finishBuild(releaseE, null, false, "boom-2", "worker-e2", 2).state().name())
                .isEqualTo("QUEUED");
        jdbc.update("UPDATE doc_release SET next_build_at = ? WHERE release_id = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1), releaseE.toBytes());
        DocRelease third = docStore.claimNext("worker-e3", 60L).orElseThrow();
        assertThat(third.buildAttempt()).isEqualTo(3);
        assertThat(docStore.finishBuild(releaseE, null, false, "boom-3", "worker-e3", 3).state().name())
                .isEqualTo("FAILED");

        // P2-08：回滚不存在 release 返回 404（不再落 409）
        mvc.perform(post(DocController.PATH_ROLLBACK, raceSiteId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"releaseId\":\"" + ObjectId.newId().value() + "\",\"expectedSiteVersion\":10}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ApiError.NOT_FOUND));

        // P1-02 运维入口：查询 FAILED outbox 并重放（真实 SQL 路径）
        ObjectId outboxEventId = ObjectId.newId();
        jdbc.update("INSERT INTO outbox(event_id, project_id, line_id, rev, type, state, next_try,"
                        + " lease_until, attempt, wait_attempt, payload, lease_token, handler_name, last_error)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, NULL, NULL, ?, ?)",
                outboxEventId.toBytes(), projectId.toBytes(), lineId.toBytes(), 3L, "test.outbox", "FAILED",
                LocalDateTime.now(ZoneOffset.UTC), 3, 0, "test-handler", "boom");
        mvc.perform(get(OutboxAdminController.PATH, projectId.value())
                        .param("state", "FAILED")
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.eventId == '" + outboxEventId.value() + "')]").exists());
        mvc.perform(post(OutboxAdminController.PATH_RETRY, projectId.value(), outboxEventId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("PENDING"))
                .andExpect(jsonPath("$.attempt").value(0))
                .andExpect(jsonPath("$.waitAttempt").value(0));
        mvc.perform(post(OutboxAdminController.PATH_RETRY, projectId.value(), outboxEventId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.OUTBOX_CONFLICT));
        mvc.perform(get(OutboxAdminController.PATH, projectId.value())
                        .param("state", "NOT_A_STATE")
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED));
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
    private JsonNode postJson(String path, Object pathVar, String body) throws Exception {
        MvcResult result = mvc.perform(post(path, pathVar)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    /** GET JSON 并断言 200，返回响应树。 */
    private JsonNode getJson(String path, Object pathVar) throws Exception {
        MvcResult result = mvc.perform(get(path, pathVar)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    @Test
    @Order(6)
    void shareSnapshotIsScopedAndRevocable() throws Exception {
        ObjectId project = ObjectId.newId();
        seedProject(project);
        ObjectId other = ObjectId.newId();
        String otherName = "reader-" + other.value();
        jdbc.update("INSERT INTO user_account (id, display_name, state, created_at) VALUES (?, ?, 'ACTIVE', UTC_TIMESTAMP(6))",
                other.toBytes(), otherName);
        jdbc.update("INSERT INTO identity (user_id, issuer, subject) VALUES (?, ?, ?)",
                other.toBytes(), IdentityProvider.LOCAL_ISSUER, otherName);
        String payload = """
                {"title":"公开文档","documents":[{"name":"查订单","method":"GET","path":"/orders/{id}",
                  "description":"订单详情","sections":[{"title":"响应","fields":[
                    {"name":"id","type":"integer","depth":0,"required":true,"description":"","example":"123"},
                    {"name":"accessToken","type":"string","depth":0,"required":false,"description":"","example":"private"},
                    {"name":"value","type":"string","depth":1,"required":false,"description":"","example":"private"},
                    {"name":"next","type":"string","depth":0,"required":false,"description":"","example":"public"}
                  ]}]}]}
                """;
        for (String scope : List.of("local", project.value())) {
            String response = mvc.perform(post(DocShareController.PROJECT_SHARES, scope)
                            .with(user(ADMIN_USERNAME)).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(payload))
                    .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
            String token = objectMapper.readTree(response).get("token").asText();
            String id = objectMapper.readTree(response).get("id").asText();
            assertThat(ObjectId.isCanonical(id)).isTrue();
            assertThat(token).matches("[A-Za-z0-9_-]{43}");
            byte[] stored = jdbc.queryForObject("SELECT snapshot_json FROM doc_share WHERE token_hash = ?",
                    byte[].class, Sha256Digest.of(token.getBytes(StandardCharsets.US_ASCII)).bytes());
            assertThat(new String(stored, StandardCharsets.UTF_8)).doesNotContain("private", token);
            mvc.perform(get(DocShareController.PROJECT_SHARES, scope).with(user(ADMIN_USERNAME)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(id))
                    .andExpect(jsonPath("$[0].createdAt").isString())
                    .andExpect(jsonPath("$[0].title").value("公开文档"))
                    .andExpect(jsonPath("$[0].documentCount").value(1))
                    .andExpect(jsonPath("$[0].token").doesNotExist())
                    .andExpect(jsonPath("$[0].documents").doesNotExist());
            mvc.perform(get(DocShareController.PROJECT_SHARES, "local").with(user(otherName)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
            String revokePath = DocShareController.PROJECT_SHARES + "/{id}";
            mvc.perform(delete(revokePath, scope, id).with(user(otherName)).with(csrf()))
                    .andExpect("local".equals(scope) ? status().isNotFound() : status().isForbidden());
            mvc.perform(delete(revokePath, "local".equals(scope) ? project.value() : "local", id)
                            .with(user(ADMIN_USERNAME)).with(csrf())).andExpect(status().isNotFound());
            mvc.perform(get(DocShareController.PUBLIC_SHARE, token)).andExpect(status().isOk())
                    .andExpect(content().json(payload.replace(",\"example\":\"private\"", ""),
                            org.springframework.test.json.JsonCompareMode.STRICT))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                            .string("Cache-Control", "no-store"));
            mvc.perform(delete(revokePath, scope, id).with(user(ADMIN_USERNAME)).with(csrf()))
                    .andExpect(status().isNoContent());
            mvc.perform(get(DocShareController.PUBLIC_SHARE, token)).andExpect(status().isNotFound());
        }
    }

    @Test
    @Order(7)
    void largeProjectSharesAllSelectedDocuments() throws Exception {
        ObjectNode request = objectMapper.createObjectNode().put("title", "全量文档");
        var docs = request.putArray("documents");
        for (int i = 0; i < 1000; i++) {
            docs.addObject().put("name", "接口" + i).put("method", "POST").put("path", "/apis/" + i)
                    .put("description", "完整说明".repeat(240)).putArray("sections");
        }
        byte[] response = mvc.perform(post(DocShareController.PROJECT_SHARES, "local").with(user(ADMIN_USERNAME))
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsBytes(request)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray();
        var created = objectMapper.readTree(response);
        mvc.perform(get(DocShareController.PUBLIC_SHARE, created.get("token").asText()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.documents.length()").value(1000))
                .andExpect(jsonPath("$.documents[999].path").value("/apis/999"));
        mvc.perform(delete(DocShareController.PROJECT_SHARES + "/{id}", "local", created.get("id").asText())
                .with(user(ADMIN_USERNAME)).with(csrf())).andExpect(status().isNoContent());
        docs.add(docs.get(0));
        mvc.perform(post(DocShareController.PROJECT_SHARES, "local").with(user(ADMIN_USERNAME))
                        .with(csrf()).contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsBytes(request)))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    @Order(8)
    void onlineShareKeepsSourcePrivateAndHonorsRevocationArchiveAndExpiry() throws Exception {
        ObjectId id = ObjectId.newId();
        ObjectNode op = document(id, "临时接口");
        op.remove(List.of("title", "body"));
        op.put("kind", "operation");
        op.putObject("manual").put("summary", "查订单");
        op.putObject("contract").put("method", "POST").put("path", "/orders");
        long rev = applyDirect(revisionStore.head(projectId, lineId).orElseThrow().rev(), upsert(op)).rev();
        String digest = ObjectDigest.full(IrObjectMapper.fromFlat(op)).toHex();
        String body = """
                {"title":"只读订单","validDays":7,"source":{"lineId":"%s","rev":%d,"objectIds":["%s"],"objectDigests":["%s"]},
                 "documents":[{"name":"查订单","method":"POST","path":"/orders","description":"","sections":[]}]}
                """.formatted(lineId.value(), rev, id.value(), digest);
        String project = projectId.value();
        for (String wrong : List.of(body.replace(id.value(), doc1Id.value()), body.replace("/orders", "/bogus"),
                body.replace("查订单", "其他操作"), body.replace(digest, "a".repeat(64)),
                body.replace(lineId.value(), ObjectId.newId().value()))) {
            mvc.perform(post(DocShareController.PROJECT_SHARES, project).with(user(ADMIN_USERNAME)).with(csrf())
                    .contentType(MediaType.APPLICATION_JSON).content(wrong)).andExpect(status().isUnprocessableEntity());
        }
        var created = objectMapper.readTree(mvc.perform(post(DocShareController.PROJECT_SHARES, project)
                .with(user(ADMIN_USERNAME)).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray());
        String token = created.get("token").asText();
        String shareId = created.get("id").asText();
        mvc.perform(get(DocShareController.PROJECT_SHARES, project).with(user(ADMIN_USERNAME)).param("all", "true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].source.rev").value(rev))
                .andExpect(jsonPath("$[0].source.objectIds[0]").value(id.value()))
                .andExpect(jsonPath("$[0].expiresAt").isString());
        mvc.perform(get(DocShareController.PUBLIC_SHARE, token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.source").doesNotExist()).andExpect(jsonPath("$.validDays").doesNotExist());
        mvc.perform(post(ProjectController.PATH_PROJECT_ARCHIVE, project).with(user(ADMIN_USERNAME)).with(csrf()))
                .andExpect(status().isOk());
        mvc.perform(get(DocShareController.PUBLIC_SHARE, token)).andExpect(status().isNotFound());
        mvc.perform(get(DocController.PATH_CONTENT, siteId.value()).with(user(ADMIN_USERNAME)))
                .andExpect(status().isConflict());
        mvc.perform(post(ProjectController.PATH_PROJECT_RESTORE, project).with(user(ADMIN_USERNAME)).with(csrf()))
                .andExpect(status().isOk());
        mvc.perform(get(DocShareController.PUBLIC_SHARE, token)).andExpect(status().isOk());
        mvc.perform(get(DocController.PATH_CONTENT, siteId.value()).with(user(ADMIN_USERNAME))).andExpect(status().isOk());
        jdbc.update("DELETE FROM role_action WHERE role_id=? AND action IN ('contract.read','docs.publish')",
                uuidBytes(ADMIN_ROLE_ID));
        try {
            mvc.perform(get(DocController.PATH_CONTENT, siteId.value()).with(user(ADMIN_USERNAME)))
                    .andExpect(status().isForbidden());
            mvc.perform(get(DocShareController.PROJECT_SHARES, project).with(user(ADMIN_USERNAME)))
                    .andExpect(status().isForbidden());
            mvc.perform(get(DocShareController.PUBLIC_SHARE, token)).andExpect(status().isNotFound());
        } finally {
            seedAuthData();
        }
        jdbc.update("UPDATE doc_share SET expires_at=UTC_TIMESTAMP(6) WHERE id=?", ObjectId.of(shareId).toBytes());
        mvc.perform(get(DocShareController.PUBLIC_SHARE, token)).andExpect(status().isNotFound());
        mvc.perform(delete(DocShareController.PROJECT_SHARES + "/" + shareId, project)
                .param("all", "true").with(user(ADMIN_USERNAME)).with(csrf())).andExpect(status().isNoContent());
    }

    /** 读取站点当前发布的 doc.json 并解析。 */
    private JsonNode getContentJson() throws Exception {
        MvcResult result = mvc.perform(get(DocController.PATH_CONTENT, siteId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static List<String> sectionTitles(JsonNode docJson) {
        java.util.List<String> titles = new java.util.ArrayList<>();
        for (JsonNode section : docJson.get("sections")) {
            titles.add(section.get("title").asText());
        }
        return titles;
    }

    // ------------------------------------------------------------------
    // 版本存储直调辅助（docs/01 §4 唯一写入口）
    // ------------------------------------------------------------------

    /** 手工构建扁平 JSON（docs/01 §2：外层固定键与其余 payload 平铺同层）。 */
    private static ObjectNode document(ObjectId id, String title) {
        ObjectNode flat = MAPPER.createObjectNode();
        flat.put("irVersion", 1);
        flat.put("id", id.value());
        flat.put("kind", ObjectKind.DOCUMENT.code());
        flat.putNull("parentId");
        flat.put("orderKey", "d" + id.value().substring(0, 8));
        flat.put("title", title);
        flat.put("body", DOC_BODY);
        return flat;
    }

    private static ChangeOp upsert(ObjectNode flat) {
        return new ChangeOp.Upsert(IrObjectMapper.fromFlat(flat), null);
    }

    /** 网页侧直调版本存储（不经同步端点），主体为播种管理员。 */
    private io.specferry.core.model.revision.ChangeResult applyDirect(long expectedRev, ChangeOp op) {
        return revisionStore.apply(new ChangeCommand(projectId, lineId,
                ObjectId.of(ADMIN_USER_ID.toString()),
                UUID.randomUUID(), expectedRev,
                Sha256Digest.of(("doc-it-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)),
                List.of(op)));
    }

    // ------------------------------------------------------------------
    // 通用辅助
    // ------------------------------------------------------------------

    /** UUID 按 BINARY(16) 大端存储，与 ObjectId.toBytes 的字节序一致。 */
    private static byte[] uuidBytes(UUID uuid) {
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }

    /** 旧任务已取得 BUILDING 查询结果，恢复后仍会执行文件移动，最后的 CAS 必须拒绝它。 */
    private void verifyTakeover(ObjectId site, ObjectId release) throws Exception {
        var checked = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        org.mockito.Mockito.doAnswer(invocation -> {
            Object snapshot = invocation.callRealMethod();
            if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                    && first.compareAndSet(true, false)) {
                checked.countDown();
                assertThat(resume.await(15, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            }
            return snapshot;
        }).when(docStore).findRelease(release);
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var late = pool.submit(worker::pollOnce);
            assertThat(checked.await(15, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            jdbc.update("UPDATE doc_release SET lease_until = ? WHERE release_id = ?",
                    LocalDateTime.now(ZoneOffset.UTC).minusSeconds(5), release.toBytes());
            assertThat(worker.pollOnce()).isOne();
            DocRelease winner = docStore.findRelease(release).orElseThrow();
            assertThat(winner.buildAttempt()).isEqualTo(2);
            assertThat(winner.state().name()).isEqualTo("READY");
            assertThat(winner.artifactId()).isNotNull();
            Path dir = DocReleaseLayout.artifactDirectory(DATA_DIR.toString(), release, winner.artifactId());
            byte[] body = Files.readAllBytes(dir.resolve(DocReleaseLayout.FILE_DOC_JSON));
            resume.countDown();
            assertThat(late.get(15, java.util.concurrent.TimeUnit.SECONDS)).isOne();
            assertThat(docStore.findSite(site).orElseThrow().currentReleaseId()).isEqualTo(release);
            DocRelease committed = docStore.findRelease(release).orElseThrow();
            assertThat(committed.artifactId()).isEqualTo(winner.artifactId());
            assertThat(committed.manifestHash()).isEqualTo(Sha256Digest.of(
                    Files.readAllBytes(dir.resolve(DocReleaseLayout.FILE_MANIFEST_JSON))));
            assertThat(Files.readAllBytes(dir.resolve(DocReleaseLayout.FILE_DOC_JSON))).isEqualTo(body);
            try (var files = Files.list(dir.getParent())) {
                assertThat(files.count()).isEqualTo(2);
            }
            worker.setSchedulerEnabled(true);
            try {
                worker.cleanupOrphans();
            } finally {
                worker.setSchedulerEnabled(false);
            }
            try (var files = Files.list(dir.getParent())) {
                assertThat(files.toList()).containsExactly(dir);
            }
            mvc.perform(get(DocController.PATH_CONTENT, site.value()).session(adminSession))
                    .andExpect(status().isOk()).andExpect(org.springframework.test.web.servlet.result
                            .MockMvcResultMatchers.content().bytes(body));
        } finally {
            resume.countDown();
            pool.shutdownNow();
        }
    }
}
