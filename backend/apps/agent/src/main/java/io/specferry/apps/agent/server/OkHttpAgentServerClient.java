package io.specferry.apps.agent.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.ChangeResult;
import io.specferry.core.model.sync.SyncBinding;
import io.specferry.core.model.sync.SyncConflictRecord;
import io.specferry.core.model.sync.SyncObjectChange;
import io.specferry.core.model.sync.SyncPlan;
import okhttp3.Cookie;
import okhttp3.CookieJar;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * {@link AgentServerClient} 的 OkHttp 实现：会话 Cookie + CSRF 头 + 服务端 DTO 精确对齐
 * （docs/02 §1.1 Agent 形态、docs/04 §3 会话）。
 *
 * <p>协议形态（与 {@code apps/server} 的控制器逐字段对齐）：
 *
 * <ul>
 *   <li><b>登录</b>：{@code POST /api/v1/auth/login}，请求体 {@code {username,password}}；
 *       免 CSRF；200 即成功，会话以 {@code JSESSIONID} Cookie 维持；401/429 →
 *       {@link AgentServerException.Kind#AUTH}。</li>
 *   <li><b>CSRF</b>：登录后的写请求（bind/plan/apply/ack 都是 POST）先从 CookieJar 取
 *       {@code XSRF-TOKEN} Cookie 值作 {@code X-XSRF-TOKEN} 请求头；无该 Cookie 时先
 *       {@code GET /api/v1/meta} 触发服务端下发（服务端 {@code CsrfCookieFilter} 对任意响应都会下发）。</li>
 *   <li><b>绑定</b>：{@code POST /api/v1/sync/bindings}，请求体 {@code {projectId,lineId,ref,subdir}}；
 *       响应为绑定视图（{@code baseRev/baseHead/baseRoot/generation/bindingId/disabled}）。</li>
 *   <li><b>计划</b>：{@code POST /api/v1/sync/plan}，请求体 {@code {projectId,bindingId?,lineId}}；
 *       响应携带 {@code planToken/baseRev/baseRoot/remoteRev/remoteRoot/generation/changes}
 *       （changes 的 {@code kind} 为小写编码、{@code payload} 为扁平形态 JSON）。</li>
 *   <li><b>提交</b>：{@code POST /api/v1/sync/apply}，请求体 {@code {projectId,bindingId?,lineId,
 *       runId,baseRev,expectedRev,planToken,generation,localHead,resultRoot,changes,conflicts}}；
 *       {@code resultRoot} 服务端不信任但请求形态要求携带（客户端未计算时为 {@code null}）；
 *       changes 映射为 {@code {op,object,id,ifDigest}}；响应解析为 {@link ChangeResult}。</li>
 *   <li><b>确认</b>：{@code POST /api/v1/sync/ack}，请求体 {@code {projectId,bindingId?,lineId,
 *       runId,resultHead,rev,rootHash}}；projectId/lineId/bindingId 取自最近一次 bind/plan
 *       记录的绑定上下文。</li>
 *   <li><b>错误</b>：401/403/429 → {@link AgentServerException.Kind#AUTH}；404/409/422 与其余
 *       非 2xx → {@link AgentServerException.Kind#PROTOCOL}，原样转发响应体 {@code code} 与
 *       {@code message}；网络失败 → {@link AgentServerException.Kind#NETWORK}。</li>
 * </ul>
 *
 * <p>实例不可并发用于多个登录会话；同一实例内 bind/plan/apply/ack 共享会话与绑定上下文。
 */
public class OkHttpAgentServerClient implements AgentServerClient {

    /** 与服务端对齐的协议路径（apps/server 的 SyncController / AuthController / MetaController）。 */
    private static final String PATH_LOGIN = "/api/v1/auth/login";
    private static final String PATH_META = "/api/v1/meta";
    private static final String PATH_BINDINGS = "/api/v1/sync/bindings";
    private static final String PATH_PLAN = "/api/v1/sync/plan";
    private static final String PATH_APPLY = "/api/v1/sync/apply";
    private static final String PATH_ACK = "/api/v1/sync/ack";

    /** CSRF 回传头名（服务端 CookieCsrfTokenRepository.withHttpOnlyFalse 的同站 BFF 形态）。 */
    private static final String HEADER_XSRF_TOKEN = "X-XSRF-TOKEN";
    private static final String COOKIE_XSRF_TOKEN = "XSRF-TOKEN";

    /** 维持服务端会话的会话 Cookie 名。 */
    private static final String COOKIE_SESSION = "JSESSIONID";

    private static final String JSON_MEDIA_TYPE = "application/json; charset=utf-8";

    /** 变更操作编码（apps/server ChangeItemDto 只接受 upsert|delete）。 */
    private static final String OP_UPSERT = "upsert";
    private static final String OP_DELETE = "delete";

    /** 请求/响应字段名（与服务端 DTO 逐字段对齐）。 */
    private static final String FIELD_USERNAME = "username";
    private static final String FIELD_PASSWORD = "password";
    private static final String FIELD_PROJECT_ID = "projectId";
    private static final String FIELD_BINDING_ID = "bindingId";
    private static final String FIELD_LINE_ID = "lineId";
    private static final String FIELD_REF = "ref";
    private static final String FIELD_SUBDIR = "subdir";
    private static final String FIELD_RUN_ID = "runId";
    private static final String FIELD_BASE_REV = "baseRev";
    private static final String FIELD_BASE_HEAD = "baseHead";
    private static final String FIELD_BASE_ROOT = "baseRoot";
    private static final String FIELD_REMOTE_REV = "remoteRev";
    private static final String FIELD_REMOTE_ROOT = "remoteRoot";
    private static final String FIELD_EXPECTED_REV = "expectedRev";
    private static final String FIELD_PLAN_TOKEN = "planToken";
    private static final String FIELD_GENERATION = "generation";
    private static final String FIELD_LOCAL_HEAD = "localHead";
    private static final String FIELD_RESULT_ROOT = "resultRoot";
    private static final String FIELD_CHANGES = "changes";
    private static final String FIELD_CONFLICTS = "conflicts";
    private static final String FIELD_RESULT_HEAD = "resultHead";
    private static final String FIELD_REV = "rev";
    private static final String FIELD_ROOT_HASH = "rootHash";
    private static final String FIELD_OP = "op";
    private static final String FIELD_OBJECT = "object";
    private static final String FIELD_ID = "id";
    private static final String FIELD_IF_DIGEST = "ifDigest";
    private static final String FIELD_OBJECT_ID = "objectId";
    private static final String FIELD_POINTER = "pointer";
    private static final String FIELD_BASE_DIGEST = "baseDigest";
    private static final String FIELD_LOCAL_DIGEST = "localDigest";
    private static final String FIELD_REMOTE_DIGEST = "remoteDigest";
    private static final String FIELD_RESOLUTION = "resolution";
    private static final String FIELD_RESOLVER = "resolver";
    private static final String FIELD_KIND = "kind";
    private static final String FIELD_PARENT_ID = "parentId";
    private static final String FIELD_ORDER_KEY = "orderKey";
    private static final String FIELD_DELETED = "deleted";
    private static final String FIELD_DIGEST = "digest";
    private static final String FIELD_PAYLOAD = "payload";
    private static final String FIELD_REPLAY = "replay";
    private static final String FIELD_DISABLED = "disabled";

    /** 统一错误响应（apps/server ApiError）的顶层字段。 */
    private static final String RESPONSE_FIELD_CODE = "code";
    private static final String RESPONSE_FIELD_MESSAGE = "message";

    /** 扁平形态的外层固定键之一：IR 主版本（docs/01 §2）。 */
    private static final String FIELD_IR_VERSION = "irVersion";

    /** 授权类失败的状态码集合：会话缺失/过期、无权限、登录限速（docs/04 §3）。 */
    private static final Set<Integer> AUTH_STATUS = Set.of(401, 403, 429);

    /** 登录端点的两个失败状态码：凭据无效与限速锁定。 */
    private static final int STATUS_UNAUTHORIZED = 401;
    private static final int STATUS_TOO_MANY_ATTEMPTS = 429;

    /** 连接与读写超时：同步请求是小负载 JSON，30 秒已宽裕。 */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration WRITE_TIMEOUT = Duration.ofSeconds(30);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final MediaType JSON = MediaType.parse(JSON_MEDIA_TYPE);

    private final OkHttpClient http;
    private final HttpUrl baseUrl;
    private final SessionCookieJar cookieJar;

    /** 最近一次 bind/plan 记录的绑定上下文，供 apply/ack 组装可选的 bindingId 与 ack 必需的字段。 */
    private volatile BindingContext context;

    /**
     * 构造客户端。
     *
     * @param serverUrl 服务端根地址（如 {@code http://127.0.0.1:8080}），必须为合法的 http/https URL
     */
    public OkHttpAgentServerClient(String serverUrl) {
        Objects.requireNonNull(serverUrl, "serverUrl must not be null");
        HttpUrl parsed = HttpUrl.parse(serverUrl);
        if (parsed == null || (!"https".equals(parsed.scheme()) && !"http".equals(parsed.scheme()))) {
            throw new IllegalArgumentException("serverUrl 必须是合法的 http/https 地址: " + serverUrl);
        }
        this.baseUrl = parsed;
        this.cookieJar = new SessionCookieJar();
        this.http = new OkHttpClient.Builder()
                .cookieJar(cookieJar)
                .connectTimeout(CONNECT_TIMEOUT)
                .readTimeout(READ_TIMEOUT)
                .writeTimeout(WRITE_TIMEOUT)
                .build();
    }

    @Override
    public void login(String username, String password) {
        Objects.requireNonNull(username, "username must not be null");
        Objects.requireNonNull(password, "password must not be null");
        ObjectNode body = MAPPER.createObjectNode();
        body.put(FIELD_USERNAME, username);
        body.put(FIELD_PASSWORD, password);
        try (Response response = http.newCall(post(PATH_LOGIN, body, false)).execute()) {
            String payload = readBody(response);
            if (response.isSuccessful()) {
                return;
            }
            if (response.code() == STATUS_UNAUTHORIZED) {
                throw new AgentServerException(AgentServerException.Kind.AUTH, "登录失败：用户名或密码错误",
                        bodyCode(payload), response.code());
            }
            if (response.code() == STATUS_TOO_MANY_ATTEMPTS) {
                throw new AgentServerException(AgentServerException.Kind.AUTH, "登录尝试过于频繁，请稍后再试",
                        bodyCode(payload), response.code());
            }
            throw protocolError("登录", payload, response.code());
        } catch (IOException e) {
            throw networkError("登录请求失败", e);
        }
    }

    @Override
    public SyncBinding bind(ObjectId projectId, ObjectId lineId, String ref, String subdir) {
        Objects.requireNonNull(projectId, "projectId must not be null");
        Objects.requireNonNull(lineId, "lineId must not be null");
        Objects.requireNonNull(ref, "ref must not be null");
        ObjectNode body = MAPPER.createObjectNode();
        body.put(FIELD_PROJECT_ID, projectId.value());
        body.put(FIELD_LINE_ID, lineId.value());
        body.put(FIELD_REF, ref);
        body.put(FIELD_SUBDIR, subdir);
        SyncBinding binding = parseBinding(postForJson(PATH_BINDINGS, body, "建立绑定"));
        this.context = new BindingContext(binding.projectId(), binding.lineId(), binding.id());
        return binding;
    }

    @Override
    public SyncPlan plan(ObjectId projectId, ObjectId lineId) {
        Objects.requireNonNull(projectId, "projectId must not be null");
        Objects.requireNonNull(lineId, "lineId must not be null");
        ObjectNode body = MAPPER.createObjectNode();
        body.put(FIELD_PROJECT_ID, projectId.value());
        putKnownBindingId(body);
        body.put(FIELD_LINE_ID, lineId.value());
        SyncPlan plan = parsePlan(postForJson(PATH_PLAN, body, "生成同步计划"));
        this.context = new BindingContext(projectId, lineId, plan.bindingId());
        return plan;
    }

    @Override
    public ChangeResult apply(ObjectId projectId, ObjectId lineId, UUID runId, long baseRev, long expectedRev,
                              String planToken, long generation, String localHead,
                              List<ChangeOp> ops, List<SyncConflictRecord> conflicts) {
        Objects.requireNonNull(projectId, "projectId must not be null");
        Objects.requireNonNull(lineId, "lineId must not be null");
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(planToken, "planToken must not be null");
        List<ChangeOp> safeOps = ops == null ? List.of() : ops;
        List<SyncConflictRecord> safeConflicts = conflicts == null ? List.of() : conflicts;
        ObjectNode body = MAPPER.createObjectNode();
        body.put(FIELD_PROJECT_ID, projectId.value());
        putKnownBindingId(body);
        body.put(FIELD_LINE_ID, lineId.value());
        body.put(FIELD_RUN_ID, runId.toString());
        body.put(FIELD_BASE_REV, baseRev);
        body.put(FIELD_EXPECTED_REV, expectedRev);
        body.put(FIELD_PLAN_TOKEN, planToken);
        body.put(FIELD_GENERATION, generation);
        body.put(FIELD_LOCAL_HEAD, localHead);
        // resultRoot 为客户端预期的根摘要，服务端独立计算并不信任；客户端未计算时按 DTO 形态携带 null
        body.put(FIELD_RESULT_ROOT, (String) null);
        body.set(FIELD_CHANGES, changesNode(safeOps));
        body.set(FIELD_CONFLICTS, conflictsNode(safeConflicts));
        return parseChangeResult(postForJson(PATH_APPLY, body, "提交同步"));
    }

    @Override
    public SyncBinding ack(UUID runId, String resultHead, long rev, Sha256Digest rootHash) {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(rootHash, "rootHash must not be null");
        BindingContext known = context;
        if (known == null) {
            throw new IllegalStateException("尚未确定绑定上下文：请先执行 bind 或 plan 再 ACK");
        }
        ObjectNode body = MAPPER.createObjectNode();
        body.put(FIELD_PROJECT_ID, known.projectId().value());
        putKnownBindingId(body);
        body.put(FIELD_LINE_ID, known.lineId().value());
        body.put(FIELD_RUN_ID, runId.toString());
        body.put(FIELD_RESULT_HEAD, resultHead);
        body.put(FIELD_REV, rev);
        body.put(FIELD_ROOT_HASH, rootHash.toHex());
        SyncBinding binding = parseBinding(postForJson(PATH_ACK, body, "确认基线"));
        this.context = new BindingContext(binding.projectId(), binding.lineId(), binding.id());
        return binding;
    }

    @Override
    public void close() {
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
    }

    // -------------------------------------------------------------------------
    // HTTP 组装与 CSRF
    // -------------------------------------------------------------------------

    /** 组装 POST 请求；withCsrf 为 true 时携带 X-XSRF-TOKEN 头。 */
    private Request post(String path, ObjectNode body, boolean withCsrf) {
        Request.Builder builder = new Request.Builder()
                .url(baseUrl.resolve(path))
                .post(RequestBody.create(body.toString(), JSON));
        if (withCsrf) {
            builder.header(HEADER_XSRF_TOKEN, requireCsrfToken());
        }
        return builder.build();
    }

    /** 带会话与 CSRF 的写请求；返回解析后的 JSON 响应体。 */
    private JsonNode postForJson(String path, ObjectNode body, String action) {
        try (Response response = http.newCall(post(path, body, true)).execute()) {
            String payload = readBody(response);
            if (!response.isSuccessful()) {
                throw writeError(action, payload, response.code());
            }
            return parseJson(payload, action);
        } catch (IOException e) {
            throw networkError(action + "请求失败", e);
        }
    }

    /** 取当前 CSRF 令牌；CookieJar 无 XSRF-TOKEN 时先 GET /api/v1/meta 触发服务端下发。 */
    private String requireCsrfToken() {
        Optional<String> existing = cookieJar.cookieValue(baseUrl.host(), COOKIE_XSRF_TOKEN);
        if (existing.isPresent()) {
            return existing.get();
        }
        Request request = new Request.Builder().url(baseUrl.resolve(PATH_META)).get().build();
        try (Response response = http.newCall(request).execute()) {
            String payload = readBody(response);
            if (!response.isSuccessful()) {
                throw protocolError("获取元信息", payload, response.code());
            }
        } catch (IOException e) {
            throw networkError("获取元信息失败", e);
        }
        return cookieJar.cookieValue(baseUrl.host(), COOKIE_XSRF_TOKEN)
                .orElseThrow(() -> new AgentServerException(AgentServerException.Kind.PROTOCOL,
                        "服务端未下发 CSRF 令牌（" + COOKIE_XSRF_TOKEN + "），无法发起写请求"));
    }

    /** 已知绑定上下文中的 bindingId（服务端可选字段）：先 bind 过才携带。 */
    private void putKnownBindingId(ObjectNode body) {
        BindingContext known = context;
        if (known != null && known.bindingId() != null) {
            body.put(FIELD_BINDING_ID, known.bindingId().value());
        }
    }

    /** 写请求的失败映射：授权类状态码 → AUTH，其余（404/409/422 等）→ PROTOCOL 并转发错误码。 */
    private AgentServerException writeError(String action, String payload, int status) {
        if (AUTH_STATUS.contains(status)) {
            return new AgentServerException(AgentServerException.Kind.AUTH,
                    status == STATUS_UNAUTHORIZED ? "登录已过期或未登录，请重新执行登录"
                            : action + "被拒绝（HTTP " + status + "）",
                    bodyCode(payload), status);
        }
        return protocolError(action, payload, status);
    }

    /** 协议类错误：响应体的 code 与 message 原样透传（不吞内部细节）。 */
    private AgentServerException protocolError(String action, String payload, int status) {
        String code = bodyCode(payload);
        String message = bodyMessage(payload);
        String summary = "服务端拒绝了" + action + "（HTTP " + status
                + (code == null ? "" : "，code=" + code) + "）：" + message;
        return new AgentServerException(AgentServerException.Kind.PROTOCOL, summary, code, status);
    }

    private AgentServerException networkError(String action, IOException cause) {
        return new AgentServerException(AgentServerException.Kind.NETWORK,
                action + "：无法连接服务端 " + baseUrl + "（" + cause.getMessage() + "）", cause);
    }

    // -------------------------------------------------------------------------
    // 请求体组装（字段名与服务端 DTO 逐字段对齐）
    // -------------------------------------------------------------------------

    /** 变更操作列表 → {@code [{op,object,id,ifDigest}]}（apps/server ChangeItemDto）。 */
    private static ArrayNode changesNode(List<ChangeOp> ops) {
        ArrayNode items = MAPPER.createArrayNode();
        for (ChangeOp op : ops) {
            ObjectNode item = items.addObject();
            if (op instanceof ChangeOp.Upsert upsert) {
                item.put(FIELD_OP, OP_UPSERT);
                item.set(FIELD_OBJECT, flatObject(upsert.object()));
                item.putNull(FIELD_ID);
                putDigest(item, FIELD_IF_DIGEST, upsert.ifDigest());
            } else if (op instanceof ChangeOp.Delete delete) {
                item.put(FIELD_OP, OP_DELETE);
                item.putNull(FIELD_OBJECT);
                item.put(FIELD_ID, delete.objectId().value());
                putDigest(item, FIELD_IF_DIGEST, delete.ifDigest());
            } else {
                throw new IllegalArgumentException("未知的变更操作类型: " + op.getClass().getName());
            }
        }
        return items;
    }

    /** 冲突处置 → {@code [{objectId,pointer,baseDigest,localDigest,remoteDigest,resolution,resolver}]}。 */
    private static ArrayNode conflictsNode(List<SyncConflictRecord> conflicts) {
        ArrayNode items = MAPPER.createArrayNode();
        for (SyncConflictRecord record : conflicts) {
            ObjectNode item = items.addObject();
            item.put(FIELD_OBJECT_ID, record.objectId().value());
            item.put(FIELD_POINTER, record.pointer());
            putDigest(item, FIELD_BASE_DIGEST, record.baseDigest());
            putDigest(item, FIELD_LOCAL_DIGEST, record.localDigest());
            putDigest(item, FIELD_REMOTE_DIGEST, record.remoteDigest());
            item.put(FIELD_RESOLUTION, record.resolution());
            item.put(FIELD_RESOLVER, record.resolver());
        }
        return items;
    }

    /** IR 对象 → 扁平形态（外层固定键与 payload 平铺同一层，docs/01 §2）。 */
    private static ObjectNode flatObject(IrObject object) {
        ObjectNode flat = MAPPER.createObjectNode();
        flat.put(FIELD_IR_VERSION, object.irVersion());
        flat.put(FIELD_ID, object.id().value());
        flat.put(FIELD_KIND, object.kind().code());
        if (object.parentId() == null) {
            flat.putNull(FIELD_PARENT_ID);
        } else {
            flat.put(FIELD_PARENT_ID, object.parentId().value());
        }
        flat.put(FIELD_ORDER_KEY, object.orderKey());
        flat.setAll(object.payload());
        return flat;
    }

    /** 摘要字段：null 时写 JSON null，保持字段形态稳定。 */
    private static void putDigest(ObjectNode node, String field, Sha256Digest digest) {
        if (digest == null) {
            node.putNull(field);
        } else {
            node.put(field, digest.toHex());
        }
    }

    // -------------------------------------------------------------------------
    // 响应解析
    // -------------------------------------------------------------------------

    /** 绑定视图 → {@link SyncBinding}（apps/server SyncBindingResponse）。 */
    private static SyncBinding parseBinding(JsonNode body) {
        String bindingId = optionalText(body, FIELD_BINDING_ID);
        return new SyncBinding(
                bindingId == null ? null : ObjectId.of(bindingId),
                ObjectId.of(requireText(body, FIELD_PROJECT_ID)),
                ObjectId.of(requireText(body, FIELD_LINE_ID)),
                requireText(body, FIELD_REF),
                body.path(FIELD_SUBDIR).asText(""),
                body.path(FIELD_BASE_REV).asLong(0),
                optionalText(body, FIELD_BASE_HEAD),
                Sha256Digest.ofHex(requireText(body, FIELD_BASE_ROOT)),
                body.path(FIELD_GENERATION).asLong(0),
                body.path(FIELD_DISABLED).asBoolean(false));
    }

    /** 计划响应 → {@link SyncPlan}（apps/server SyncPlanResponse；kind 为小写编码）。 */
    private static SyncPlan parsePlan(JsonNode body) {
        List<SyncObjectChange> changes = new ArrayList<>();
        JsonNode items = body.path(FIELD_CHANGES);
        if (items.isArray()) {
            for (JsonNode item : items) {
                changes.add(new SyncObjectChange(
                        ObjectId.of(requireText(item, FIELD_OBJECT_ID)),
                        ObjectKind.fromCode(requireText(item, FIELD_KIND)),
                        optionalObjectId(item, FIELD_PARENT_ID),
                        requireText(item, FIELD_ORDER_KEY),
                        item.path(FIELD_DELETED).asBoolean(false),
                        Sha256Digest.ofHex(requireText(item, FIELD_DIGEST)),
                        objectPayload(item)));
            }
        }
        return new SyncPlan(
                requireText(body, FIELD_PLAN_TOKEN),
                body.path(FIELD_BASE_REV).asLong(0),
                Sha256Digest.ofHex(requireText(body, FIELD_BASE_ROOT)),
                body.path(FIELD_REMOTE_REV).asLong(0),
                Sha256Digest.ofHex(requireText(body, FIELD_REMOTE_ROOT)),
                changes,
                body.path(FIELD_GENERATION).asLong(0),
                ObjectId.of(requireText(body, FIELD_BINDING_ID)));
    }

    /** 提交响应 → {@link ChangeResult}（apps/server ChangeResponse）。 */
    private static ChangeResult parseChangeResult(JsonNode body) {
        return new ChangeResult(
                body.path(FIELD_REV).asLong(0),
                Sha256Digest.ofHex(requireText(body, FIELD_ROOT_HASH)),
                body.path(FIELD_REPLAY).asBoolean(false));
    }

    /** 差量 payload 必须是 JSON 对象（墓碑为 null）。 */
    private static ObjectNode objectPayload(JsonNode item) {
        JsonNode payload = item.get(FIELD_PAYLOAD);
        if (payload == null || payload.isNull()) {
            return null;
        }
        if (!payload.isObject()) {
            throw new IllegalStateException("计划差量的 payload 必须是 JSON 对象");
        }
        return (ObjectNode) payload;
    }

    // -------------------------------------------------------------------------
    // JSON 与 Cookie 基础设施
    // -------------------------------------------------------------------------

    private static String readBody(Response response) throws IOException {
        ResponseBody body = response.body();
        return body == null ? "" : body.string();
    }

    private static JsonNode parseJson(String payload, String action) {
        try {
            return MAPPER.readTree(payload);
        } catch (IOException e) {
            throw new AgentServerException(AgentServerException.Kind.PROTOCOL,
                    action + "的响应不是合法 JSON", null, null, e);
        }
    }

    /** 统一错误响应（apps/server ApiError）里的稳定错误码；响应体非 JSON 时返回 null。 */
    private static String bodyCode(String payload) {
        return optionalStringField(payload, RESPONSE_FIELD_CODE);
    }

    /** 统一错误响应里的面向人消息；响应体非 JSON 时回退为原文。 */
    private static String bodyMessage(String payload) {
        String message = optionalStringField(payload, RESPONSE_FIELD_MESSAGE);
        if (message != null) {
            return message;
        }
        return payload.isBlank() ? "（无响应体）" : payload;
    }

    private static String optionalStringField(String payload, String field) {
        try {
            return optionalText(MAPPER.readTree(payload), field);
        } catch (IOException e) {
            return null;
        }
    }

    private static String requireText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual()) {
            throw new IllegalStateException("响应缺少必需的文本字段: " + field);
        }
        return value.textValue();
    }

    private static String optionalText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        return value.asText();
    }

    private static ObjectId optionalObjectId(JsonNode node, String field) {
        String text = optionalText(node, field);
        return text == null ? null : ObjectId.of(text);
    }

    /** 绑定上下文：ack 必需的 projectId/lineId 与可选 bindingId 的来源。 */
    private record BindingContext(ObjectId projectId, ObjectId lineId, ObjectId bindingId) {
    }

    /**
     * 内存 CookieJar：只接收会话与 CSRF Cookie（{@code JSESSIONID} 与 {@code XSRF-TOKEN}），
     * 按主机存放、同名覆盖；进程结束即消失（凭据不落盘，docs/02 §1.1）。
     */
    private static final class SessionCookieJar implements CookieJar {

        private final ConcurrentMap<String, ConcurrentMap<String, Cookie>> byHost = new ConcurrentHashMap<>();

        @Override
        public void saveFromResponse(HttpUrl url, List<Cookie> cookies) {
            ConcurrentMap<String, Cookie> hostCookies =
                    byHost.computeIfAbsent(url.host(), host -> new ConcurrentHashMap<>());
            for (Cookie cookie : cookies) {
                if (isTracked(cookie.name())) {
                    hostCookies.put(cookie.name(), cookie);
                }
            }
        }

        @Override
        public List<Cookie> loadForRequest(HttpUrl url) {
            ConcurrentMap<String, Cookie> hostCookies = byHost.get(url.host());
            if (hostCookies == null) {
                return List.of();
            }
            List<Cookie> matched = new ArrayList<>();
            for (Cookie cookie : hostCookies.values()) {
                if (cookie.matches(url)) {
                    matched.add(cookie);
                }
            }
            return List.copyOf(matched);
        }

        Optional<String> cookieValue(String host, String name) {
            ConcurrentMap<String, Cookie> hostCookies = byHost.get(host);
            if (hostCookies == null) {
                return Optional.empty();
            }
            Cookie cookie = hostCookies.get(name);
            return cookie == null ? Optional.empty() : Optional.of(cookie.value());
        }

        private static boolean isTracked(String name) {
            return COOKIE_SESSION.equals(name) || COOKIE_XSRF_TOKEN.equals(name);
        }
    }
}
