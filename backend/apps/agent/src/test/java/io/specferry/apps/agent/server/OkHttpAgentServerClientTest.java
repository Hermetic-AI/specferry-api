package io.specferry.apps.agent.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.sync.SyncConflictRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link OkHttpAgentServerClient} 集成测试：JDK {@code com.sun.net.httpserver} 假服务（随机端口）。
 *
 * <p>覆盖：login 请求体字段名与服务端 DTO 一致且成功后存 Cookie；plan 请求体字段名一致；
 * CSRF 头在第二个 POST 出现（登录响应无）；401 → AUTH（含服务端 code 透传）；409 → PROTOCOL；
 * 连接拒绝 → NETWORK；apply 请求体形态与响应解析为 {@code ChangeResult}。
 */
class OkHttpAgentServerClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String USERNAME = "alice";
    private static final String PASSWORD = "pw-123456";
    private static final String SESSION_COOKIE = "JSESSIONID=session-1; Path=/; HttpOnly";
    private static final String CSRF_COOKIE = "XSRF-TOKEN=csrf-token-1; Path=/";
    private static final String CSRF_TOKEN_VALUE = "csrf-token-1";

    /** 64 位十六进制样例摘要（SHA-256 of 空串）。 */
    private static final String HEX = Sha256Digest.of(new byte[0]).toHex();

    private static final String LOGIN_PATH = "/api/v1/auth/login";
    private static final String META_PATH = "/api/v1/meta";
    private static final String BINDINGS_PATH = "/api/v1/sync/bindings";
    private static final String PLAN_PATH = "/api/v1/sync/plan";
    private static final String APPLY_PATH = "/api/v1/sync/apply";
    private static final String ACK_PATH = "/api/v1/sync/ack";

    private final StubServer stub = new StubServer();

    private final ObjectId projectId = ObjectId.of(UUID.randomUUID().toString());
    private final ObjectId lineId = ObjectId.of(UUID.randomUUID().toString());
    private final ObjectId bindingId = ObjectId.of(UUID.randomUUID().toString());
    private final UUID runId = UUID.randomUUID();

    @AfterEach
    void closeServer() {
        stub.close();
    }

    private OkHttpAgentServerClient client() {
        return new OkHttpAgentServerClient("http://127.0.0.1:" + stub.port());
    }

    // -------------------------------------------------------------------------
    // login
    // -------------------------------------------------------------------------

    @Test
    void loginSendsDtoFieldNamesAndStoresSessionCookie() {
        stub.route(LOGIN_PATH, 200, "{\"userId\":\"u1\",\"displayName\":\"Alice\",\"username\":\"alice\"}",
                SESSION_COOKIE, CSRF_COOKIE);
        stub.route(META_PATH, 200, "{\"name\":\"SpecFerry\",\"version\":\"dev\",\"apiVersion\":\"v1\"}");
        stub.route(BINDINGS_PATH, 200, bindingJson());
        try (OkHttpAgentServerClient client = client()) {
            client.login(USERNAME, PASSWORD);
            client.bind(projectId, lineId, "refs/heads/main", "");
        }
        StubServer.Call login = stub.call(LOGIN_PATH);
        JsonNode body = readJson(login.body());
        assertThat(body.get("username").asText()).isEqualTo(USERNAME);
        assertThat(body.get("password").asText()).isEqualTo(PASSWORD);
        // 登录端点免 CSRF：第一个 POST 不携带 X-XSRF-TOKEN
        assertThat(login.header("X-XSRF-TOKEN")).isNull();
        // 会话 Cookie 已保存：后续请求自动携带 JSESSIONID
        assertThat(stub.call(BINDINGS_PATH).header("Cookie")).contains("JSESSIONID=session-1");
    }

    @Test
    void unauthorizedLoginBecomesAuthWithServerCode() {
        stub.route(LOGIN_PATH, 401, "{\"code\":\"UNAUTHENTICATED\",\"message\":\"认证失败，请重新登录\"}");
        try (OkHttpAgentServerClient client = client()) {
            assertThatThrownBy(() -> client.login(USERNAME, PASSWORD))
                    .isInstanceOfSatisfying(AgentServerException.class, e -> {
                        assertThat(e.kind()).isEqualTo(AgentServerException.Kind.AUTH);
                        assertThat(e.code()).isEqualTo("UNAUTHENTICATED");
                    });
        }
    }

    @Test
    void rateLimitedLoginBecomesAuth() {
        stub.route(LOGIN_PATH, 429, "{\"code\":\"TOO_MANY_ATTEMPTS\",\"message\":\"登录尝试过于频繁，请稍后再试\"}");
        try (OkHttpAgentServerClient client = client()) {
            assertThatThrownBy(() -> client.login(USERNAME, PASSWORD))
                    .isInstanceOfSatisfying(AgentServerException.class,
                            e -> assertThat(e.kind()).isEqualTo(AgentServerException.Kind.AUTH));
        }
    }

    @Test
    void connectionRefusedBecomesNetworkFailure() throws IOException {
        int closedPort = findClosedPort();
        try (OkHttpAgentServerClient client = new OkHttpAgentServerClient("http://127.0.0.1:" + closedPort)) {
            assertThatThrownBy(() -> client.login(USERNAME, PASSWORD))
                    .isInstanceOfSatisfying(AgentServerException.class,
                            e -> assertThat(e.kind()).isEqualTo(AgentServerException.Kind.NETWORK));
        }
    }

    // -------------------------------------------------------------------------
    // CSRF
    // -------------------------------------------------------------------------

    @Test
    void csrfHeaderAppearsOnSecondPost() {
        stub.route(LOGIN_PATH, 200, "{}", SESSION_COOKIE);
        stub.route(META_PATH, 200, "{}", CSRF_COOKIE);
        stub.route(BINDINGS_PATH, 200, bindingJson());
        try (OkHttpAgentServerClient client = client()) {
            client.login(USERNAME, PASSWORD);
            // 登录响应未带 XSRF-TOKEN Cookie：写请求前应先 GET /api/v1/meta 触发下发
            client.bind(projectId, lineId, "refs/heads/main", "");
        }
        StubServer.Call meta = stub.call(META_PATH);
        assertThat(meta.method()).isEqualTo("GET");
        StubServer.Call bind = stub.call(BINDINGS_PATH);
        assertThat(bind.header("X-XSRF-TOKEN")).isEqualTo(CSRF_TOKEN_VALUE);
    }

    // -------------------------------------------------------------------------
    // bind
    // -------------------------------------------------------------------------

    @Test
    void bindSendsDtoFieldNamesAndParsesBinding() {
        stub.route(LOGIN_PATH, 200, "{}", SESSION_COOKIE, CSRF_COOKIE);
        stub.route(BINDINGS_PATH, 200, bindingJson());
        try (OkHttpAgentServerClient client = client()) {
            client.login(USERNAME, PASSWORD);
            io.specferry.core.model.sync.SyncBinding binding =
                    client.bind(projectId, lineId, "refs/heads/main", "");
            JsonNode body = readJson(stub.call(BINDINGS_PATH).body());
            assertThat(body.get("projectId").asText()).isEqualTo(projectId.value());
            assertThat(body.get("lineId").asText()).isEqualTo(lineId.value());
            assertThat(body.get("ref").asText()).isEqualTo("refs/heads/main");
            assertThat(body.has("subdir")).isTrue();

            assertThat(binding.projectId().value()).isEqualTo(projectId.value());
            assertThat(binding.lineId().value()).isEqualTo(lineId.value());
            assertThat(binding.id()).isNotNull();
            assertThat(binding.id().value()).isEqualTo(bindingId.value());
            assertThat(binding.ref()).isEqualTo("refs/heads/main");
            assertThat(binding.subdir()).isEmpty();
            assertThat(binding.baseRev()).isZero();
            assertThat(binding.generation()).isZero();
            assertThat(binding.baseRoot().toHex()).isEqualTo(HEX);
            assertThat(binding.disabled()).isFalse();
        }
    }

    @Test
    void conflictResponseBecomesProtocolWithServerCode() {
        stub.route(LOGIN_PATH, 200, "{}", SESSION_COOKIE, CSRF_COOKIE);
        stub.route(BINDINGS_PATH, 409,
                "{\"code\":\"BASE_EXPIRED\",\"message\":\"绑定唯一键冲突\"}");
        try (OkHttpAgentServerClient client = client()) {
            client.login(USERNAME, PASSWORD);
            assertThatThrownBy(() -> client.bind(projectId, lineId, "refs/heads/main", ""))
                    .isInstanceOfSatisfying(AgentServerException.class, e -> {
                        assertThat(e.kind()).isEqualTo(AgentServerException.Kind.PROTOCOL);
                        assertThat(e.code()).isEqualTo("BASE_EXPIRED");
                        assertThat(e.statusCode()).isEqualTo(409);
                        assertThat(e.getMessage()).contains("BASE_EXPIRED").contains("绑定唯一键冲突");
                    });
        }
    }

    @Test
    void expiredSessionOnWriteBecomesAuth() {
        stub.route(LOGIN_PATH, 200, "{}", SESSION_COOKIE, CSRF_COOKIE);
        stub.route(BINDINGS_PATH, 401, "{\"code\":\"UNAUTHENTICATED\",\"message\":\"需要登录后访问\"}");
        try (OkHttpAgentServerClient client = client()) {
            client.login(USERNAME, PASSWORD);
            assertThatThrownBy(() -> client.bind(projectId, lineId, "refs/heads/main", ""))
                    .isInstanceOfSatisfying(AgentServerException.class,
                            e -> assertThat(e.kind()).isEqualTo(AgentServerException.Kind.AUTH));
        }
    }

    // -------------------------------------------------------------------------
    // plan
    // -------------------------------------------------------------------------

    @Test
    void planRequestCarriesDtoFieldNamesAndParsesPlan() {
        stub.route(LOGIN_PATH, 200, "{}", SESSION_COOKIE, CSRF_COOKIE);
        stub.route(BINDINGS_PATH, 200, bindingJson());
        stub.route(PLAN_PATH, 200, planJson());
        try (OkHttpAgentServerClient client = client()) {
            client.login(USERNAME, PASSWORD);
            client.bind(projectId, lineId, "refs/heads/main", "");
            io.specferry.core.model.sync.SyncPlan plan = client.plan(projectId, lineId);

            JsonNode body = readJson(stub.call(PLAN_PATH).body());
            assertThat(body.get("projectId").asText()).isEqualTo(projectId.value());
            assertThat(body.get("lineId").asText()).isEqualTo(lineId.value());
            // bind 之后客户端已记住 bindingId，作为服务端可选字段携带
            assertThat(body.get("bindingId").asText()).isEqualTo(bindingId.value());

            assertThat(plan.planToken()).isEqualTo("plan-token-hex");
            assertThat(plan.baseRev()).isZero();
            assertThat(plan.baseRoot().toHex()).isEqualTo(HEX);
            assertThat(plan.remoteRev()).isEqualTo(5L);
            assertThat(plan.remoteRoot().toHex()).isEqualTo(HEX);
            assertThat(plan.generation()).isEqualTo(1L);
            assertThat(plan.bindingId().value()).isEqualTo(bindingId.value());
            assertThat(plan.changes()).hasSize(2);
            assertThat(plan.changes().get(0).kind()).isEqualTo(ObjectKind.FOLDER);
            assertThat(plan.changes().get(0).deleted()).isFalse();
            assertThat(plan.changes().get(0).payload().get("name").asText()).isEqualTo("orders");
            assertThat(plan.changes().get(1).deleted()).isTrue();
            assertThat(plan.changes().get(1).payload()).isNull();
            assertThat(plan.changes().get(1).kind()).isEqualTo(ObjectKind.OPERATION);
        }
    }

    // -------------------------------------------------------------------------
    // apply
    // -------------------------------------------------------------------------

    @Test
    void applySendsDtoShapeAndParsesChangeResult() {
        stub.route(LOGIN_PATH, 200, "{}", SESSION_COOKIE, CSRF_COOKIE);
        stub.route(APPLY_PATH, 200, applyJson());
        try (OkHttpAgentServerClient client = client()) {
            client.login(USERNAME, PASSWORD);
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("name", "orders");
            ObjectId folderId = ObjectId.of(UUID.randomUUID().toString());
            ObjectId deletedId = ObjectId.of(UUID.randomUUID().toString());
            List<ChangeOp> ops = List.of(
                    new ChangeOp.Upsert(IrObject.of(ObjectKind.FOLDER, folderId, null, "0001", payload), null),
                    new ChangeOp.Delete(deletedId, Sha256Digest.of(new byte[0])));
            List<SyncConflictRecord> conflicts = List.of(new SyncConflictRecord(
                    deletedId, "/paths", null, Sha256Digest.of(new byte[0]), null,
                    SyncConflictRecord.RESOLUTION_KEPT_LOCAL, null));

            io.specferry.core.model.revision.ChangeResult result = client.apply(
                    projectId, lineId, runId, 0L, 5L, "plan-token-hex", 1L, "3e4a-commit",
                    ops, conflicts);

            JsonNode body = readJson(stub.call(APPLY_PATH).body());
            assertThat(body.get("projectId").asText()).isEqualTo(projectId.value());
            assertThat(body.get("lineId").asText()).isEqualTo(lineId.value());
            assertThat(body.get("runId").asText()).isEqualTo(runId.toString());
            assertThat(body.get("baseRev").asLong()).isZero();
            assertThat(body.get("expectedRev").asLong()).isEqualTo(5L);
            assertThat(body.get("planToken").asText()).isEqualTo("plan-token-hex");
            assertThat(body.get("generation").asLong()).isEqualTo(1L);
            assertThat(body.get("localHead").asText()).isEqualTo("3e4a-commit");
            // resultRoot 服务端忽略，但请求形态要求携带（客户端未计算时为 null）
            assertThat(body.has("resultRoot")).isTrue();
            assertThat(body.get("resultRoot").isNull()).isTrue();

            JsonNode changes = body.get("changes");
            assertThat(changes.isArray()).isTrue();
            assertThat(changes.size()).isEqualTo(2);
            JsonNode upsert = changes.get(0);
            assertThat(upsert.get("op").asText()).isEqualTo("upsert");
            JsonNode flat = upsert.get("object");
            assertThat(flat.get("irVersion").asInt()).isEqualTo(1);
            assertThat(flat.get("id").asText()).isEqualTo(folderId.value());
            assertThat(flat.get("kind").asText()).isEqualTo("folder");
            assertThat(flat.get("parentId").isNull()).isTrue();
            assertThat(flat.get("orderKey").asText()).isEqualTo("0001");
            // payload 与外层固定键平铺同一层（docs/01 §2）
            assertThat(flat.get("name").asText()).isEqualTo("orders");
            JsonNode delete = changes.get(1);
            assertThat(delete.get("op").asText()).isEqualTo("delete");
            assertThat(delete.get("id").asText()).isEqualTo(deletedId.value());
            assertThat(delete.get("ifDigest").asText()).isEqualTo(HEX);

            JsonNode conflictItem = body.get("conflicts").get(0);
            assertThat(conflictItem.get("objectId").asText()).isEqualTo(deletedId.value());
            assertThat(conflictItem.get("resolution").asText()).isEqualTo("kept_local");
            assertThat(conflictItem.get("localDigest").asText()).isEqualTo(HEX);

            assertThat(result.rev()).isEqualTo(7L);
            assertThat(result.rootHash().toHex()).isEqualTo(HEX);
            assertThat(result.replay()).isFalse();
        }
    }

    // -------------------------------------------------------------------------
    // ack
    // -------------------------------------------------------------------------

    @Test
    void ackUsesRememberedContextAndParsesBinding() {
        stub.route(LOGIN_PATH, 200, "{}", SESSION_COOKIE, CSRF_COOKIE);
        stub.route(BINDINGS_PATH, 200, bindingJson());
        stub.route(ACK_PATH, 200, bindingJson(7L, "result-head", 1L));
        try (OkHttpAgentServerClient client = client()) {
            client.login(USERNAME, PASSWORD);
            client.bind(projectId, lineId, "refs/heads/main", "");
            io.specferry.core.model.sync.SyncBinding binding =
                    client.ack(runId, "result-head", 7L, Sha256Digest.of(new byte[0]));

            JsonNode body = readJson(stub.call(ACK_PATH).body());
            assertThat(body.get("projectId").asText()).isEqualTo(projectId.value());
            assertThat(body.get("lineId").asText()).isEqualTo(lineId.value());
            assertThat(body.get("bindingId").asText()).isEqualTo(bindingId.value());
            assertThat(body.get("runId").asText()).isEqualTo(runId.toString());
            assertThat(body.get("resultHead").asText()).isEqualTo("result-head");
            assertThat(body.get("rev").asLong()).isEqualTo(7L);
            assertThat(body.get("rootHash").asText()).isEqualTo(HEX);
            assertThat(binding.baseRev()).isEqualTo(7L);
            assertThat(binding.baseHead()).isEqualTo("result-head");
            assertThat(binding.generation()).isEqualTo(1L);
        }
    }

    @Test
    void ackWithoutContextFailsFast() {
        try (OkHttpAgentServerClient client = client()) {
            assertThatThrownBy(() -> client.ack(runId, "result-head", 7L, Sha256Digest.of(new byte[0])))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    // -------------------------------------------------------------------------
    // 假服务与测试数据
    // -------------------------------------------------------------------------

    private JsonNode readJson(String payload) {
        try {
            return MAPPER.readTree(payload);
        } catch (IOException e) {
            throw new IllegalStateException("测试响应不是合法 JSON: " + payload, e);
        }
    }

    private String bindingJson() {
        return bindingJson(0L, null, 0L);
    }

    private String bindingJson(long baseRev, String baseHead, long generation) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("projectId", projectId.value());
        body.put("lineId", lineId.value());
        body.put("ref", "refs/heads/main");
        body.put("subdir", "");
        body.put("baseRev", baseRev);
        body.put("baseHead", baseHead);
        body.put("baseRoot", HEX);
        body.put("generation", generation);
        body.put("bindingId", bindingId.value());
        body.put("disabled", false);
        return body.toString();
    }

    private String planJson() {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("bindingId", bindingId.value());
        body.put("planToken", "plan-token-hex");
        body.put("baseRev", 0);
        body.put("baseRoot", HEX);
        body.put("remoteRev", 5);
        body.put("remoteRoot", HEX);
        body.put("generation", 1);
        var changes = body.putArray("changes");
        ObjectNode active = changes.addObject();
        active.put("objectId", ObjectId.of(UUID.randomUUID().toString()).value());
        active.put("kind", "folder");
        active.putNull("parentId");
        active.put("orderKey", "0001");
        active.put("deleted", false);
        active.put("digest", HEX);
        ObjectNode payload = active.putObject("payload");
        payload.put("name", "orders");
        ObjectNode tombstone = changes.addObject();
        tombstone.put("objectId", ObjectId.of(UUID.randomUUID().toString()).value());
        tombstone.put("kind", "operation");
        tombstone.put("parentId", ObjectId.of(UUID.randomUUID().toString()).value());
        tombstone.put("orderKey", "0002");
        tombstone.put("deleted", true);
        tombstone.put("digest", HEX);
        tombstone.putNull("payload");
        return body.toString();
    }

    private String applyJson() {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("rev", 7);
        body.put("rootHash", HEX);
        body.put("replay", false);
        body.put("currentRev", 7);
        body.put("currentRootHash", HEX);
        body.put("bindingId", bindingId.value());
        return body.toString();
    }

    /** 取一个当前未被监听的回环端口（先占住再释放，存在极小竞态，测试可接受）。 */
    private static int findClosedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    /** 记录请求的假服务：按路径路由，返回固定状态码与响应体，可携带多个 Set-Cookie。 */
    private static final class StubServer implements AutoCloseable {

        /** 一次请求的记录。 */
        record Call(String path, String method, Map<String, List<String>> headers, String body) {

            /** 大小写不敏感地取单个请求头。 */
            String header(String name) {
                List<String> values = headers.get(name);
                if (values != null && !values.isEmpty()) {
                    return values.get(0);
                }
                // com.sun.net.httpserver 对部分头会做键规范化，回退线性查找
                for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                    if (entry.getKey().equalsIgnoreCase(name) && !entry.getValue().isEmpty()) {
                        return entry.getValue().get(0);
                    }
                }
                return null;
            }
        }

        private final HttpServer server;
        private final ConcurrentLinkedQueue<Call> calls = new ConcurrentLinkedQueue<>();

        StubServer() {
            try {
                server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            } catch (IOException e) {
                throw new IllegalStateException("假服务启动失败", e);
            }
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        void route(String path, int status, String body, String... setCookies) {
            server.createContext(path, exchange -> {
                String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                calls.add(new Call(path, exchange.getRequestMethod(),
                        exchange.getRequestHeaders(), requestBody));
                for (String cookie : setCookies) {
                    exchange.getResponseHeaders().add("Set-Cookie", cookie);
                }
                byte[] payload = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(status, payload.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(payload);
                }
                exchange.close();
            });
        }

        Call call(String path) {
            return calls.stream().filter(call -> call.path().equals(path)).findFirst()
                    .orElseThrow(() -> new AssertionError("没有收到对 " + path + " 的请求"));
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
