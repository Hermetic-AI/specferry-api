package io.specferry.apps.server.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.specferry.apps.server.admin.AdminTool;
import io.specferry.apps.server.auth.AuthController;
import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.apps.server.docs.DocBuildWorker;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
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

import jakarta.servlet.http.Cookie;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 全新实例自助流程端到端（B08）：引导 bootstrap（或已初始化实例上独立随机身份）→ 管理员登录 →
 * 创建项目并返回 main 协作线（rev=0/rootHash）→ 导入最小 OpenAPI fixture → 导出 JSON 且可重复导出 →
 * 建站（成员站）→ 发布 rev1 → worker 构建 READY 并切站 → content / index.html 可读 →
 * 成员与审计可查询。走真实 MySQL（Flyway V1–V7）。
 *
 * <p>需要环境变量 {@code SF_IT_MYSQL_URL}（可选 {@code SF_IT_MYSQL_USER} /
 * {@code SF_IT_MYSQL_PASSWORD}）；未设置时整类跳过，默认构建不依赖数据库。
 *
 * <p>可重复执行：每次运行使用随机 workspace/user/role/project/site 命名，不依赖清库，也不清空其他
 * IT 的数据。实例尚无管理员时经 {@code AdminTool bootstrap} 生成一次性引导码并走真实 bootstrap
 * 兑换（覆盖全新实例首次初始化）；实例已有管理员（例如同库已跑过 {@code AuthFlowIt}）时按
 * {@code DocPublishFlowIt} 口径播种独立随机用户/空间/管理员角色绑定。构建 worker 的调度开关在
 * {@code @BeforeEach} 关闭，产物构建一律显式 {@code pollOnce()} 驱动。
 */
@EnabledIfEnvironmentVariable(named = EndToEndFlowIt.ENV_URL, matches = ".+")
@SpringBootTest
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@org.springframework.test.context.TestPropertySource(properties = "specferry.auth.legacy-bootstrap=true")
class EndToEndFlowIt {

    static final String ENV_URL = "SF_IT_MYSQL_URL";
    private static final String ENV_USER = "SF_IT_MYSQL_USER";
    private static final String ENV_PASSWORD = "SF_IT_MYSQL_PASSWORD";

    private static final String CSRF_COOKIE = "XSRF-TOKEN";
    private static final String CSRF_HEADER = "X-XSRF-TOKEN";

    private static final String BOOTSTRAP_CODE_PATTERN = "[A-Za-z0-9]{32}";
    private static final String FIXTURE_RESOURCE = "/openapi/get-order.json";
    private static final String AUDIENCE_MEMBERS = "MEMBERS";

    /** 本次运行唯一后缀：随机 workspace/user/role/project/site 命名，避免与其他 IT/历史运行冲突。 */
    private static final String RUN_SUFFIX = UUID.randomUUID().toString().replace("-", "").substring(0, 10);

    /** worker 产物数据目录：独立临时目录，避免污染运行目录。 */
    private static final Path DATA_DIR = createDataDir();

    /** 用例间共享的生命周期状态（按 @Order 串联）。 */
    private static ObjectId adminUserId;
    private static String adminUsername;
    private static String adminPassword;
    private static ObjectId workspaceId;
    private static String workspaceSlug;
    private static ObjectId roleId;
    private static boolean bootstrapped;

    private static MockHttpSession adminSession;
    private static String adminCsrf;
    private static ObjectId projectId;
    private static ObjectId lineId;
    private static ObjectId siteId;
    private static ObjectId releaseId;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private DocBuildWorker worker;

    @Autowired
    private ObjectMapper objectMapper;

    private static Path createDataDir() {
        try {
            return Files.createTempDirectory("specferry-e2e-it");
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
    void prepare() {
        // 关闭后台调度轮询，构建由测试显式 pollOnce() 触发，避免与断言竞态
        worker.setSchedulerEnabled(false);
        if (adminUserId != null) {
            ensureAuthData();
        }
    }

    @AfterEach
    void cleanOutboxRows() {
        if (projectId != null) {
            jdbc.update("DELETE FROM outbox WHERE project_id = ?", projectId.toBytes());
        }
    }

    // ------------------------------------------------------------------
    // 场景 1：全新实例 bootstrap（或已初始化实例独立播种）→ 登录
    // ------------------------------------------------------------------

    @Test
    @Order(1)
    void bootstrapOrSeedIdentityAndLogin() throws Exception {
        if (hasInstanceAdmin()) {
            // 同库已跑过其他 IT（实例已初始化）：播种独立随机用户/空间/管理员角色绑定
            adminUserId = ObjectId.newId();
            adminUsername = "e2e-" + RUN_SUFFIX;
            adminPassword = "e2e-admin-" + RUN_SUFFIX;
            workspaceId = ObjectId.newId();
            workspaceSlug = "it-e2e-" + RUN_SUFFIX;
            roleId = ObjectId.newId();
            ensureAuthData();
            bootstrapped = false;
        } else {
            // 全新实例：AdminTool 生成一次性引导码，再经真实 bootstrap 端点兑换
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            int exit = new AdminTool().run(new String[] {"bootstrap"},
                    new PrintStream(out, true, StandardCharsets.UTF_8),
                    new PrintStream(err, true, StandardCharsets.UTF_8), adminToolEnv());
            assertThat(exit).as("全新实例 bootstrap 应成功生成引导码，stderr=%s",
                    err.toString(StandardCharsets.UTF_8)).isZero();
            Matcher matcher = Pattern.compile(BOOTSTRAP_CODE_PATTERN)
                    .matcher(out.toString(StandardCharsets.UTF_8));
            assertThat(matcher.find()).as("引导码应打印到 stdout").isTrue();
            String bootstrapCode = matcher.group();

            String username = "e2e-" + RUN_SUFFIX;
            String password = "e2e-admin-" + RUN_SUFFIX;
            MvcResult redeemed = mvc.perform(post(AuthController.PATH_BOOTSTRAP)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"code\":\"" + bootstrapCode + "\",\"username\":\"" + username
                                    + "\",\"password\":\"" + password + "\",\"displayName\":\"E2E 实例管理员\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.username").value(username))
                    .andReturn();
            JsonNode body = objectMapper.readTree(
                    redeemed.getResponse().getContentAsString(StandardCharsets.UTF_8));
            adminUserId = ObjectId.of(body.get("userId").asText());
            adminUsername = username;
            adminPassword = password;
            List<byte[]> defaultWorkspace = jdbc.query(
                    "SELECT id FROM " + AuthSchema.TABLE_WORKSPACE + " WHERE slug = ?",
                    (rs, rowNum) -> rs.getBytes("id"), AuthSchema.DEFAULT_WORKSPACE_SLUG);
            assertThat(defaultWorkspace).as("bootstrap 应创建默认空间 default").hasSize(1);
            workspaceId = ObjectId.fromBytes(defaultWorkspace.get(0));
            workspaceSlug = AuthSchema.DEFAULT_WORKSPACE_SLUG;
            roleId = ObjectId.fromBytes(jdbc.queryForObject(
                    "SELECT id FROM role WHERE workspace_id=? AND code='admin' AND builtin=TRUE",
                    byte[].class, workspaceId.toBytes()));
            ensureAuthData();
            bootstrapped = true;
        }

        // 真实登录（Argon2id）换取会话与 CSRF 令牌（docs/04 §3）
        MvcResult login = mvc.perform(post(AuthController.PATH_LOGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + adminUsername + "\",\"password\":\"" + adminPassword + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(adminUserId.value()))
                .andExpect(jsonPath("$.username").value(adminUsername))
                .andReturn();
        adminSession = (MockHttpSession) login.getRequest().getSession(false);
        assertThat(adminSession).as("登录成功应创建 HttpSession").isNotNull();
        adminCsrf = login.getResponse().getCookie(CSRF_COOKIE).getValue();

        // me：会话内返回当前用户
        mvc.perform(get(AuthController.PATH_ME).session(adminSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(adminUserId.value()));

        if (bootstrapped) {
            Long bootstrapAudits = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM " + AuthSchema.TABLE_AUDIT_EVENT
                            + " WHERE action = ? AND decision = 'ALLOW' AND actor_id = ?",
                    Long.class, AuthSchema.ACTION_AUTH_BOOTSTRAP, adminUserId.toBytes());
            assertThat(bootstrapAudits).as("引导码兑换应写审计").isGreaterThanOrEqualTo(1L);
        }
    }

    // ------------------------------------------------------------------
    // 场景 2：创建项目并原子返回默认协作线 main（rev=0 / 空线根摘要）
    // ------------------------------------------------------------------

    @Test
    @Order(2)
    void createProjectReturnsMainLine() throws Exception {
        JsonNode created = postJson(ProjectController.PATH_PROJECTS,
                "{\"workspaceId\":\"" + workspaceId.value() + "\",\"slug\":\"e2e-proj-" + RUN_SUFFIX
                        + "\",\"displayName\":\"E2E 自助项目\"}");
        assertThat(created.get("projectId").asText()).isNotBlank();
        assertThat(created.get("workspaceId").asText()).isEqualTo(workspaceId.value());
        assertThat(created.get("slug").asText()).isEqualTo("e2e-proj-" + RUN_SUFFIX);
        assertThat(created.get("state").asText()).isEqualTo("ACTIVE");
        assertThat(created.get("defaultLineName").asText()).isEqualTo("main");
        assertThat(created.get("defaultLineId").asText()).isNotBlank();
        assertThat(created.get("rev").asLong()).isZero();
        assertThat(created.get("rootHash").asText()).isEqualTo(ObjectDigest.emptyRoot().toHex());
        projectId = ObjectId.of(created.get("projectId").asText());
        lineId = ObjectId.of(created.get("defaultLineId").asText());
    }

    // ------------------------------------------------------------------
    // 场景 3：导入最小 OpenAPI fixture → 导出 JSON 成功且可重复导出
    // ------------------------------------------------------------------

    @Test
    @Order(3)
    void importOpenApiAndExportRepeatably() throws Exception {
        byte[] fixture = fixtureBytes();

        MvcResult preview = mvc.perform(post(ImportExportController.PATH_IMPORT_PREVIEW, projectId.value(), lineId.value())
                        .session(adminSession).cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf).contentType(MediaType.APPLICATION_JSON).content(fixture))
                .andExpect(status().isOk()).andReturn();
        String token = objectMapper.readTree(preview.getResponse().getContentAsByteArray()).get("planToken").asText();
        mvc.perform(post(ImportExportController.PATH_IMPORT, projectId.value(), lineId.value())
                        .queryParam("expectedRev", "0").queryParam("planToken", token)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixture))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rev").value(1))
                .andExpect(jsonPath("$.replay").value(false))
                .andExpect(jsonPath("$.counts.operations").value(1))
                .andExpect(jsonPath("$.counts.schemas").value(1))
                .andExpect(jsonPath("$.counts.folders").value(1))
                .andExpect(jsonPath("$.counts.hasSettings").value(true));

        // 同一登录会话可从已导入的快照检索契约。测试项目不在模型白名单中。
        JsonNode answer = postJson("/api/v1/projects/{projectId}/lines/{lineId}/assistant/ask",
                projectId.value(), lineId.value(), "{\"question\":\"查询订单\",\"rev\":1}");
        assertThat(answer.path("mode").asText()).isEqualTo("search");
        assertThat(answer.path("sources").path(0).path("path").asText()).isEqualTo("/orders/{id}");

        // 首次导出：200、附件名 openapi.json、文档语义等价
        MvcResult first = mvc.perform(get(ImportExportController.PATH_EXPORT, projectId.value(), lineId.value())
                        .param("format", "json")
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("Content-Disposition",
                        org.hamcrest.Matchers.containsString("openapi.json")))
                .andReturn();
        String firstBody = first.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(firstBody).isNotBlank();
        JsonNode document = objectMapper.readTree(firstBody);
        assertThat(document.path("openapi").asText()).isEqualTo("3.0.3");
        assertThat(document.path("info").path("title").asText()).isEqualTo("订单服务");
        assertThat(document.path("paths").has("/orders/{id}")).isTrue();
        assertThat(document.path("paths").path("/orders/{id}").path("get").path("summary").asText())
                .isEqualTo("查询订单");
        assertThat(document.path("components").path("schemas").has("OrderView")).isTrue();

        // 可重复导出：再次导出内容与首次完全一致
        MvcResult second = mvc.perform(get(ImportExportController.PATH_EXPORT, projectId.value(), lineId.value())
                        .param("format", "json")
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andReturn();
        assertThat(second.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(firstBody);
    }

    // ------------------------------------------------------------------
    // 场景 4：建站 → 发布 rev1 → worker 构建 READY 并切站 → content / index.html
    // ------------------------------------------------------------------

    @Test
    @Order(4)
    void createSitePublishRevOneAndServeContent() throws Exception {
        JsonNode site = postJson(DocController.PATH_PROJECT_SITES, projectId.value(),
                "{\"slug\":\"docs-" + RUN_SUFFIX + "\",\"audience\":\"" + AUDIENCE_MEMBERS + "\"}");
        assertThat(site.get("siteId").asText()).isNotBlank();
        assertThat(site.get("projectId").asText()).isEqualTo(projectId.value());
        assertThat(site.get("audience").asText()).isEqualTo(AUDIENCE_MEMBERS);
        assertThat(site.get("currentReleaseId").isNull()).isTrue();
        assertThat(site.get("lockVersion").asLong()).isZero();
        siteId = ObjectId.of(site.get("siteId").asText());

        JsonNode release = postJson(DocController.PATH_RELEASES, siteId.value(),
                "{\"projectId\":\"" + projectId.value() + "\",\"lineId\":\"" + lineId.value()
                        + "\",\"rev\":1,\"expectedSiteVersion\":0}");
        assertThat(release.get("state").asText()).isEqualTo("QUEUED");
        assertThat(release.get("rev").asLong()).isEqualTo(1L);
        assertThat(release.get("manifestHash").isNull()).isTrue();
        releaseId = ObjectId.of(release.get("releaseId").asText());

        // 显式驱动 worker（可能先认领同库其他遗留 QUEUED 发布），直到本发布 READY 并切站
        JsonNode detail = getJson(DocController.PATH_SITE, siteId.value());
        int polls = 0;
        while (!isReleaseReady(detail, releaseId) && polls < 200) {
            int built = worker.pollOnce();
            polls++;
            detail = getJson(DocController.PATH_SITE, siteId.value());
            if (built == 0) {
                break;
            }
        }
        assertThat(isReleaseReady(detail, releaseId))
                .as("发布应构建为 READY 并切站（poll 次数=%d）：%s", polls, detail).isTrue();
        assertThat(detail.get("site").get("currentReleaseId").asText()).isEqualTo(releaseId.value());
        assertThat(detail.get("site").get("lockVersion").asLong()).isEqualTo(2L);
        JsonNode releaseView = findRelease(detail, releaseId);
        assertThat(releaseView.get("state").asText()).isEqualTo("READY");
        assertThat(releaseView.get("manifestHash").asText()).hasSize(64);
        assertThat(releaseView.get("error").isNull()).isTrue();

        // content：doc.json 原文，sourceRev=1，sections 非空
        MvcResult contentResult = mvc.perform(get(DocController.PATH_CONTENT, siteId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andReturn();
        String contentBody = contentResult.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(contentBody).isNotBlank();
        JsonNode docJson = objectMapper.readTree(contentBody);
        assertThat(docJson.get("sourceRev").asText()).isEqualTo("1");
        assertThat(docJson.get("sections").isArray()).isTrue();
        assertThat(docJson.get("sections").size()).isGreaterThan(0);

        // index.html：整页 HTML 且内容非空
        MvcResult indexResult = mvc.perform(get(DocController.PATH_INDEX_HTML, siteId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andReturn();
        String html = indexResult.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(html).isNotBlank();
        assertThat(html).contains("<!DOCTYPE html>");
    }

    // ------------------------------------------------------------------
    // 场景 5：成员与审计可查询（审计含操作）
    // ------------------------------------------------------------------

    @Test
    @Order(5)
    void membersAndAuditsAreQueryable() throws Exception {
        mvc.perform(get(MemberController.PATH_MEMBERS + "/roles", projectId.value()).session(adminSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].code").isNotEmpty())
                .andExpect(jsonPath("$[0].actions").isArray());
        MvcResult membersResult = mvc.perform(get(MemberController.PATH_MEMBERS, projectId.value())
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode members = objectMapper.readTree(
                membersResult.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(members.isArray()).isTrue();
        boolean foundAdmin = false;
        for (JsonNode member : members) {
            if (adminUserId.value().equals(member.path("userId").asText())) {
                foundAdmin = true;
                assertThat(member.path("username").asText()).isEqualTo(adminUsername);
                assertThat(member.path("state").asText()).isEqualTo("ACTIVE");
            }
        }
        assertThat(foundAdmin).as("项目成员列表应包含当前管理员：%s", members).isTrue();

        // 审计查询：按项目过滤，至少包含创建项目的 ALLOW 审计且操作主体为当前管理员
        MvcResult auditsResult = mvc.perform(get(AuditController.PATH_AUDITS)
                        .param("projectId", projectId.value())
                        .param("page", "0")
                        .param("size", "100")
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode audits = objectMapper.readTree(
                auditsResult.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(audits.path("items").isArray()).isTrue();
        assertThat(audits.path("total").asLong()).isGreaterThanOrEqualTo(1L);
        boolean foundProjectCreate = false;
        for (JsonNode item : audits.path("items")) {
            if ("project.create".equals(item.path("action").asText())
                    && adminUserId.value().equals(item.path("actorId").asText())
                    && "ALLOW".equals(item.path("decision").asText())) {
                foundProjectCreate = true;
                assertThat(item.path("projectId").asText()).isEqualTo(projectId.value());
                assertThat(item.path("resourceType").asText()).isEqualTo("project");
            }
        }
        assertThat(foundProjectCreate).as("审计查询应包含 project.create 操作：%s", audits).isTrue();
    }

    // ------------------------------------------------------------------
    // 身份播种辅助
    // ------------------------------------------------------------------

    @Test
    @Order(6)
    void secondMemberChangesReviewedLineThenAdminReconfirmsPublishesAndRollsBack() throws Exception {
        ObjectId member = ObjectId.newId();
        ObjectId writerRole = ObjectId.newId();
        String username = "writer-" + RUN_SUFFIX;
        String password = "test-pass-" + RUN_SUFFIX;
        String code = "it-writer-" + RUN_SUFFIX;
        jdbc.update("INSERT INTO user_account(id, display_name, state, created_at) VALUES (?, ?, ?, ?)",
                member.toBytes(), "契约编辑", AuthSchema.STATE_ACTIVE, LocalDateTime.now(ZoneOffset.UTC));
        jdbc.update("INSERT INTO identity(user_id,issuer,subject,password_hash) VALUES (?,?,?,?)",
                member.toBytes(), IdentityProvider.LOCAL_ISSUER, username, passwordEncoder.encode(password));
        jdbc.update("INSERT INTO role(workspace_id,id,code,builtin) VALUES (?,?,?,FALSE)",
                workspaceId.toBytes(), writerRole.toBytes(), code);
        for (String action : java.util.List.of("contract.read", "contract.write")) {
            jdbc.update("INSERT INTO role_action(role_id, action) VALUES (?,?)", writerRole.toBytes(), action);
        }
        postJson(MemberController.PATH_MEMBERS, projectId.value(),
                objectMapper.writeValueAsString(Map.of("username", username, "roleCode", code)));
        MvcResult login = mvc.perform(post(AuthController.PATH_LOGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(Map.of("username", username, "password", password))))
                .andExpect(status().isOk()).andReturn();
        MockHttpSession writer = (MockHttpSession) login.getRequest().getSession(false);
        String csrf = login.getResponse().getCookie(CSRF_COOKIE).getValue();
        String original = new String(fixtureBytes(), StandardCharsets.UTF_8);
        String mine = original.replace("订单详情", "确认后的订单详情");
        String theirs = original.replace("订单详情", "成员更新的订单详情");
        JsonNode first = postJson(ImportExportController.PATH_IMPORT_PREVIEW, projectId.value(), lineId.value(), mine);
        String operationId = null;
        for (JsonNode change : first.get("changes")) {
            if ("update".equals(change.path("action").asText()) && "operation".equals(change.path("kind").asText())) {
                operationId = change.get("objectId").asText();
            }
        }
        assertThat(operationId).isNotBlank();
        MvcResult other = mvc.perform(post(ImportExportController.PATH_IMPORT_PREVIEW, projectId.value(), lineId.value())
                        .session(writer).cookie(new Cookie(CSRF_COOKIE, csrf)).header(CSRF_HEADER, csrf)
                        .contentType(MediaType.APPLICATION_JSON).content(theirs))
                .andExpect(status().isOk()).andReturn();
        JsonNode competing = objectMapper.readTree(other.getResponse().getContentAsByteArray());
        applyReviewed(writer, csrf, competing, theirs).andExpect(status().isOk()).andExpect(jsonPath("$.rev").value(2));
        applyReviewed(adminSession, adminCsrf, first, mine).andExpect(status().isConflict());
        JsonNode renewed = postJson(ImportExportController.PATH_IMPORT_PREVIEW, projectId.value(), lineId.value(), mine);
        applyReviewed(adminSession, adminCsrf, renewed, mine)
                .andExpect(status().isOk()).andExpect(jsonPath("$.rev").value(3));
        MvcResult snapshot = mvc.perform(get(ProjectController.PATH_SNAPSHOT, projectId.value(), lineId.value())
                        .session(writer)).andExpect(status().isOk()).andExpect(jsonPath("$.rev").value(3)).andReturn();
        JsonNode objects = objectMapper.readTree(snapshot.getResponse().getContentAsByteArray()).get("objects");
        boolean readSame = false;
        for (JsonNode row : objects) {
            if (operationId.equals(row.path("object").path("id").asText())) {
                assertThat(row.toString()).contains("确认后的订单详情");
                readSame = true;
            }
        }
        assertThat(readSame).isTrue();
        JsonNode published = postJson(DocController.PATH_RELEASES, siteId.value(),
                objectMapper.writeValueAsString(Map.of("projectId", projectId.value(), "lineId", lineId.value(),
                        "rev", 3, "expectedSiteVersion", 2)));
        ObjectId newer = ObjectId.of(published.get("releaseId").asText());
        JsonNode detail = getJson(DocController.PATH_SITE, siteId.value());
        for (int i = 0; i < 200 && !isReleaseReady(detail, newer); i++) {
            worker.pollOnce();
            detail = getJson(DocController.PATH_SITE, siteId.value());
        }
        assertThat(detail.at("/site/currentReleaseId").asText()).isEqualTo(newer.value());
        JsonNode restored = postJson(DocController.PATH_ROLLBACK, siteId.value(), objectMapper.writeValueAsString(
                Map.of("releaseId", releaseId.value(), "expectedSiteVersion", detail.at("/site/lockVersion").asLong())));
        assertThat(restored.path("currentReleaseId").asText()).isEqualTo(releaseId.value());
        assertThat(getJson(ProjectController.PATH_SNAPSHOT, projectId.value(), lineId.value()).get("rev").asLong())
                .isEqualTo(3);
    }

    private org.springframework.test.web.servlet.ResultActions applyReviewed(
            MockHttpSession session, String csrf, JsonNode plan, String document) throws Exception {
        return mvc.perform(post(ImportExportController.PATH_IMPORT, projectId.value(), lineId.value())
                .session(session).cookie(new Cookie(CSRF_COOKIE, csrf)).header(CSRF_HEADER, csrf)
                .header(ImportExportController.IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                .queryParam("expectedRev", plan.get("baseRev").asText())
                .queryParam("planToken", plan.get("planToken").asText())
                .contentType(MediaType.APPLICATION_JSON).content(document));
    }

    private boolean hasInstanceAdmin() {
        Long count = jdbc.queryForObject(AuthSchema.SQL_HAS_INSTANCE_ADMIN, Long.class);
        return count != null && count > 0;
    }

    /**
     * 幂等确保当前测试身份可用（固定于本次运行的随机 ID，不触碰其他 IT 数据）：
     * 用户/身份/空间/成员/管理员角色（全部动作）/workspace 作用域绑定。
     */
    private void ensureAuthData() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_USER_ACCOUNT + "(id, display_name, state, created_at)"
                        + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE display_name = VALUES(display_name),"
                        + " state = VALUES(state)",
                adminUserId.toBytes(), "E2E 管理员", AuthSchema.STATE_ACTIVE, now);
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_IDENTITY + "(user_id, issuer, subject, password_hash)"
                        + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE password_hash = VALUES(password_hash)",
                adminUserId.toBytes(), IdentityProvider.LOCAL_ISSUER, adminUsername,
                passwordEncoder.encode(adminPassword));
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_WORKSPACE + "(id, slug, state)"
                        + " VALUES (?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                workspaceId.toBytes(), workspaceSlug, AuthSchema.STATE_ACTIVE);
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_WORKSPACE_MEMBER + "(workspace_id, user_id, state, joined_at)"
                        + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE state = VALUES(state)",
                workspaceId.toBytes(), adminUserId.toBytes(), AuthSchema.STATE_ACTIVE, now);
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE + "(workspace_id, id, code, builtin)"
                        + " VALUES (?, ?, ?, TRUE) ON DUPLICATE KEY UPDATE code = VALUES(code)",
                workspaceId.toBytes(), roleId.toBytes(), AuthSchema.ROLE_ADMIN);
        for (Action action : Action.values()) {
            jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE_ACTION + "(role_id, action) VALUES (?, ?)"
                    + " ON DUPLICATE KEY UPDATE action = VALUES(action)", roleId.toBytes(), action.code());
        }
        jdbc.update("INSERT INTO " + AuthSchema.TABLE_ROLE_BINDING
                        + "(workspace_id, subject_type, subject_id, scope_type, scope_id, role_id, expires_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, NULL)"
                        + " ON DUPLICATE KEY UPDATE role_id = VALUES(role_id)",
                workspaceId.toBytes(), AuthSchema.SUBJECT_TYPE_USER, adminUserId.toBytes(),
                AuthSchema.SCOPE_TYPE_WORKSPACE, workspaceId.toBytes(), roleId.toBytes());
    }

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

    // ------------------------------------------------------------------
    // HTTP / 断言辅助
    // ------------------------------------------------------------------

    /** POST JSON 并断言 200，返回响应树。 */
    private JsonNode postJson(String path, Object... varsAndBody) throws Exception {
        // 最后一项为请求体，其余为路径变量
        String body = (String) varsAndBody[varsAndBody.length - 1];
        Object[] vars = new Object[varsAndBody.length - 1];
        System.arraycopy(varsAndBody, 0, vars, 0, vars.length);
        MvcResult result = mvc.perform(post(path, vars)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
        assertThat(result.getResponse().getStatus())
                .as("POST %s 应返回 200，实际 %d，响应=%s", path, result.getResponse().getStatus(),
                        result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo(200);
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    /** GET JSON 并断言 200，返回响应树。 */
    private JsonNode getJson(String path, Object... vars) throws Exception {
        MvcResult result = mvc.perform(get(path, vars)
                        .session(adminSession)
                        .cookie(new Cookie(CSRF_COOKIE, adminCsrf))
                        .header(CSRF_HEADER, adminCsrf))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static boolean isReleaseReady(JsonNode siteDetail, ObjectId targetReleaseId) {
        if (siteDetail == null) {
            return false;
        }
        JsonNode current = siteDetail.path("site").path("currentReleaseId");
        if (current.isNull() || current.isMissingNode()
                || !targetReleaseId.value().equals(current.asText())) {
            return false;
        }
        JsonNode release = findRelease(siteDetail, targetReleaseId);
        return release != null && "READY".equals(release.path("state").asText())
                && !release.path("manifestHash").isNull();
    }

    private static JsonNode findRelease(JsonNode siteDetail, ObjectId targetReleaseId) {
        for (JsonNode release : siteDetail.path("releases")) {
            if (targetReleaseId.value().equals(release.path("releaseId").asText())) {
                return release;
            }
        }
        return null;
    }

    /** 读取类路径上的最小 OpenAPI fixture（与 ImportExportApiIt 同源）。 */
    private static byte[] fixtureBytes() {
        try (var in = EndToEndFlowIt.class.getResourceAsStream(FIXTURE_RESOURCE)) {
            assertThat(in).as("测试资源 %s 应存在", FIXTURE_RESOURCE).isNotNull();
            return in.readAllBytes();
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读取导入 fixture 失败", e);
        }
    }
}
