package io.specferry.apps.server.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.apps.server.api.dto.ChangeItemDto;
import io.specferry.apps.server.api.dto.ChangeResponse;
import io.specferry.apps.server.api.dto.SyncAckRequestDto;
import io.specferry.apps.server.api.dto.SyncApplyRequestDto;
import io.specferry.apps.server.api.dto.SyncBindingRequestDto;
import io.specferry.apps.server.api.dto.SyncBindingResponse;
import io.specferry.apps.server.api.dto.SyncBindingUpdateRequestDto;
import io.specferry.apps.server.api.dto.SyncConflictItemDto;
import io.specferry.apps.server.api.dto.SyncPlanChangeDto;
import io.specferry.apps.server.api.dto.SyncPlanRequestDto;
import io.specferry.apps.server.api.dto.SyncPlanResponse;
import io.specferry.apps.server.api.dto.SyncRunResponse;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.SyncBindingNotFoundException;
import io.specferry.apps.server.service.SyncRunNotFoundException;
import io.specferry.apps.server.service.SyncService;
import io.specferry.apps.server.web.TraceIdFilter;
import io.specferry.core.model.InvalidIrException;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.IrObjectMapper;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.model.revision.StoredObject;
import io.specferry.core.model.sync.SyncBinding;
import io.specferry.core.model.sync.SyncConflictRecord;
import io.specferry.core.model.sync.SyncObjectChange;
import io.specferry.core.model.sync.SyncPlan;
import io.specferry.core.model.sync.SyncResult;
import io.specferry.core.model.sync.SyncRunView;
import io.specferry.core.model.sync.SyncStore;
import io.specferry.core.policy.Action;
import io.specferry.core.policy.AuditEvent;
import io.specferry.core.policy.AuditSink;
import io.specferry.core.policy.Effect;
import io.specferry.core.policy.SubjectType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Git 双向同步服务实现（docs/01 §5「同步协议与恢复」）。
 *
 * <p>提交主体与 RBAC（docs/04 §2–§3）：{@code principalName} 经 {@link UserDirectory} 解析为真实
 * 用户 ID，随后经 {@link ProjectAccessGuard} 授权 {@code project.sync}；绑定存在性在此核对（404），
 * 防漂移校验、幂等 run 与基线推进全部由 {@link SyncStore} 在单事务内完成。各协作者同样经
 * {@link ObjectProvider} 延迟解析——守卫缺席时跳过 RBAC（仅供无 DB 且只装配 mock 存储的测试上下文），
 * 身份目录缺席是装配错误。run → 项目的反查走 {@code sync_run JOIN sync_binding} 直查（与 auth 域
 * 的 JdbcTemplate 直查同口径）。
 *
 * <p>字段级权限与业务校验：apply 在 {@code project.sync} 之外，按与 {@code ChangeServiceImpl}
 * 相同的字段差异口径校验 manual.write / test.write（守卫缺席时跳过）；并对最终对象集校验
 * parentId 存在且为 FOLDER、无环、SETTINGS 至多一个、OPERATION 必有 contract.method 与以 "/"
 * 开头的 contract.path（失败 422）。最终对象集先合并全部操作再校验，批内父子顺序不影响结果。
 */
@Service
public class SyncServiceImpl implements SyncService {

    private static final Logger log = LoggerFactory.getLogger(SyncServiceImpl.class);

    private static final String FIELD_PROJECT_ID = "projectId";
    private static final String FIELD_LINE_ID = "lineId";
    private static final String FIELD_BINDING_ID = "bindingId";
    private static final String FIELD_REF = "ref";
    private static final String FIELD_RUN_ID = "runId";
    private static final String FIELD_PLAN_TOKEN = "planToken";
    private static final String FIELD_ROOT_HASH = "rootHash";
    private static final String FIELD_CHANGES = "changes";
    private static final String FIELD_CONFLICTS = "conflicts";
    private static final String FIELD_OP = "op";
    private static final String FIELD_OBJECT = "object";
    private static final String FIELD_ID = "id";
    private static final String FIELD_IF_DIGEST = "ifDigest";
    private static final String FIELD_RESOLUTION = "resolution";

    private static final String MESSAGE_NOT_UUID = "必须是规范形式的 UUID v4";
    private static final String MESSAGE_NOT_DIGEST = "必须是 64 位十六进制字符串";

    /** 合法处置结论（docs/01 §5「合并」），与 core 的 {@code SyncConflictRecord} 常量一致。 */
    private static final Set<String> RESOLUTIONS = Set.of(SyncConflictRecord.RESOLUTION_KEPT_LOCAL,
            SyncConflictRecord.RESOLUTION_KEPT_REMOTE, SyncConflictRecord.RESOLUTION_MANUAL);

    /** 人工说明字段组（需 manual.write）：document 对象与 manual 字段。 */
    private static final Set<String> MANUAL_KEYS = Set.of("manual");
    private static final Set<ObjectKind> MANUAL_KINDS = Set.of(ObjectKind.DOCUMENT);
    /** 样例与测试字段组（需 test.write）：examples/tests 字段与 example/test/scenario 对象。 */
    private static final Set<String> TEST_KEYS = Set.of("examples", "tests");
    private static final Set<ObjectKind> TEST_KINDS = Set.of(ObjectKind.EXAMPLE, ObjectKind.TEST, ObjectKind.SCENARIO);

    /** GET runs 按 runId 反查项目归属（docs/04 §2.2：授权前先定位资源）。 */
    private static final String SELECT_RUN_PROJECT =
            "SELECT b.project_id FROM sync_run r JOIN sync_binding b ON b.id = r.binding_id"
                    + " WHERE r.run_id = ?";

    /** 审计事件归属空间：项目行上的 workspace_id。 */
    private static final String SELECT_PROJECT_WORKSPACE =
            "SELECT workspace_id FROM project WHERE id = ?";

    /** 同步域审计动作与资源类型（不记录请求正文/凭据，仅资源 ID 与结果）。 */
    private static final String ACTION_BINDING_CREATE = "sync.binding.create";
    private static final String ACTION_BINDING_UPDATE = "sync.binding.update";
    private static final String ACTION_BINDING_DISABLE = "sync.binding.disable";
    private static final String ACTION_RUN_APPLY = "sync.run.apply";
    private static final String ACTION_RUN_ACK = "sync.run.ack";
    private static final String ACTION_RUN_ABANDON = "sync.run.abandon";
    private static final String RESOURCE_BINDING = "sync_binding";
    private static final String RESOURCE_RUN = "sync_run";

    private final ObjectProvider<SyncStore> syncStoreProvider;
    private final ObjectProvider<UserDirectory> userDirectoryProvider;
    private final ObjectProvider<ProjectAccessGuard> accessGuardProvider;
    private final ObjectProvider<RevisionStore> revisionStoreProvider;
    private final ObjectProvider<JdbcTemplate> jdbcTemplateProvider;
    private final ObjectProvider<AuditSink> auditSinkProvider;

    public SyncServiceImpl(ObjectProvider<SyncStore> syncStoreProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider,
            ObjectProvider<RevisionStore> revisionStoreProvider,
            ObjectProvider<JdbcTemplate> jdbcTemplateProvider,
            ObjectProvider<AuditSink> auditSinkProvider) {
        this.syncStoreProvider = syncStoreProvider;
        this.userDirectoryProvider = userDirectoryProvider;
        this.accessGuardProvider = accessGuardProvider;
        this.revisionStoreProvider = revisionStoreProvider;
        this.jdbcTemplateProvider = jdbcTemplateProvider;
        this.auditSinkProvider = auditSinkProvider;
    }

    @Override
    public SyncBindingResponse createBinding(SyncBindingRequestDto request, String principalName) {
        ObjectId project = parseObjectId(request.projectId(), FIELD_PROJECT_ID);
        ObjectId line = parseObjectId(request.lineId(), FIELD_LINE_ID);
        ObjectId actorId = resolveActorAndAuthorize(project, principalName);
        SyncStore store = syncStore();
        // 幂等回查：同唯一键已存在时不重复写创建审计
        String normalizedRef = request.ref() == null ? "" : request.ref().trim();
        String normalizedSubdir = normalize(request.subdir());
        boolean existed = store.listBindings(project, line).stream()
                .anyMatch(binding -> binding.ref().equals(normalizedRef)
                        && binding.subdir().equals(normalizedSubdir));
        SyncBinding binding = store.initBinding(project, line, request.ref(), request.subdir(), actorId);
        if (!existed) {
            recordAudit(project, actorId, ACTION_BINDING_CREATE, RESOURCE_BINDING, binding.id(),
                    "BINDING_CREATED");
        }
        return toResponse(binding);
    }

    @Override
    public List<SyncBindingResponse> listBindings(String projectId, String lineId, String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId line = lineId == null || lineId.isBlank() ? null : parseObjectId(lineId, FIELD_LINE_ID);
        resolveActorAndAuthorize(project, principalName);
        return syncStore().listBindings(project, line).stream().map(SyncServiceImpl::toResponse).toList();
    }

    @Override
    public SyncBindingResponse getBinding(String bindingId, String principalName) {
        ObjectId id = parseObjectId(bindingId, FIELD_BINDING_ID);
        ObjectId actorId = userDirectory().requireByUsername(principalName).userId();
        SyncBinding binding = syncStore().findBindingById(id)
                .orElseThrow(() -> new SyncBindingNotFoundException("同步绑定不存在"));
        authorize(binding.projectId(), actorId);
        return toResponse(binding);
    }

    @Override
    public SyncBindingResponse updateBinding(String bindingId, SyncBindingUpdateRequestDto request,
            String principalName) {
        ObjectId id = parseObjectId(bindingId, FIELD_BINDING_ID);
        ObjectId actorId = userDirectory().requireByUsername(principalName).userId();
        SyncStore store = syncStore();
        SyncBinding existing = store.findBindingById(id)
                .orElseThrow(() -> new SyncBindingNotFoundException("同步绑定不存在"));
        authorize(existing.projectId(), actorId);
        if (request == null || (request.ref() == null && request.subdir() == null)) {
            throw new ChangeValidationException(FIELD_REF, "至少需要提供 ref 或 subdir 之一");
        }
        String ref = existing.ref();
        if (request.ref() != null) {
            if (request.ref().isBlank()) {
                throw new ChangeValidationException(FIELD_REF, "ref 不能为空");
            }
            ref = request.ref().trim();
        }
        // subdir 省略（null）保持原值；显式空串表示整个仓库
        String subdir = request.subdir() != null ? request.subdir() : existing.subdir();
        SyncBinding updated = store.updateBinding(id, ref, subdir);
        recordAudit(existing.projectId(), actorId, ACTION_BINDING_UPDATE, RESOURCE_BINDING, id,
                "BINDING_UPDATED");
        return toResponse(updated);
    }

    @Override
    public SyncBindingResponse disableBinding(String bindingId, String principalName) {
        ObjectId id = parseObjectId(bindingId, FIELD_BINDING_ID);
        ObjectId actorId = userDirectory().requireByUsername(principalName).userId();
        SyncStore store = syncStore();
        SyncBinding binding = store.findBindingById(id)
                .orElseThrow(() -> new SyncBindingNotFoundException("同步绑定不存在"));
        authorize(binding.projectId(), actorId);
        SyncBinding disabled = store.disableBinding(id);
        // 幂等：已禁用绑定再次禁用不重复写审计
        if (!binding.disabled()) {
            recordAudit(binding.projectId(), actorId, ACTION_BINDING_DISABLE, RESOURCE_BINDING, id,
                    "BINDING_DISABLED");
        }
        return toResponse(disabled);
    }

    @Override
    public SyncPlanResponse plan(SyncPlanRequestDto request, String principalName) {
        ObjectId project = parseObjectId(request.projectId(), FIELD_PROJECT_ID);
        ObjectId line = parseObjectId(request.lineId(), FIELD_LINE_ID);
        resolveActorAndAuthorize(project, principalName);
        return toResponse(syncStore().plan(project, line, requireBinding(project, line, request.bindingId())));
    }

    @Override
    public ChangeResponse apply(SyncApplyRequestDto request, String principalName) {
        ObjectId project = parseObjectId(request.projectId(), FIELD_PROJECT_ID);
        ObjectId line = parseObjectId(request.lineId(), FIELD_LINE_ID);
        UUID runId = parseUuid(request.runId(), FIELD_RUN_ID);
        // planToken 在入口先做十六进制校验，防漂移比对由存储在事务内重算完成
        parseDigest(request.planToken(), FIELD_PLAN_TOKEN);
        ObjectId actorId = resolveActorAndAuthorize(project, principalName);
        ObjectId bindingId = requireBinding(project, line, request.bindingId());
        List<ChangeOp> ops = buildOps(request.changes());
        List<SyncConflictRecord> conflicts = buildConflicts(request.conflicts());
        // resultRoot 为客户端自报值，服务端独立计算摘要并忽略它（docs/01 §5「提交」）
        SyncResult result = syncStore().applySync(project, line, actorId, runId,
                request.baseRev(), request.expectedRev(), request.planToken(), request.generation(),
                normalize(request.localHead()), ops, conflicts, bindingId, () -> {
                    List<StoredObject> existing = loadExisting(project, line, ops);
                    authorizeFieldWrites(ops, project, actorId, accessGuardProvider.getIfAvailable(), existing);
                    validateObjectSet(ops, existing);
                });
        recordAudit(project, actorId, ACTION_RUN_APPLY, RESOURCE_RUN, runResourceId(runId),
                result.replay() ? "SYNC_REPLAYED" : "SYNC_APPLIED");
        return new ChangeResponse(result.rev(), result.rootHash().toHex(), result.replay(),
                result.rev(), result.rootHash().toHex(), result.bindingId().value());
    }

    @Override
    public SyncBindingResponse ack(SyncAckRequestDto request, String principalName) {
        ObjectId project = parseObjectId(request.projectId(), FIELD_PROJECT_ID);
        ObjectId line = parseObjectId(request.lineId(), FIELD_LINE_ID);
        UUID runId = parseUuid(request.runId(), FIELD_RUN_ID);
        Sha256Digest rootHash = parseDigest(request.rootHash(), FIELD_ROOT_HASH);
        ObjectId actorId = resolveActorAndAuthorize(project, principalName);
        SyncBinding binding = syncStore().ack(runId, normalize(request.resultHead()), request.rev(), rootHash,
                project, line, request.bindingId() == null ? null : parseObjectId(request.bindingId(), FIELD_BINDING_ID));
        recordAudit(project, actorId, ACTION_RUN_ACK, RESOURCE_RUN, runResourceId(runId), "SYNC_ACKED");
        return toResponse(binding);
    }

    @Override
    public SyncRunResponse run(String runId, String principalName) {
        UUID id = parseUuid(runId, FIELD_RUN_ID);
        // 先解析主体，再按 run 反查项目归属后授权（docs/04 §2.2）
        ObjectId actorId = userDirectory().requireByUsername(principalName).userId();
        ObjectId projectId = projectOfRun(id);
        if (projectId == null) {
            throw new SyncRunNotFoundException("同步 run 不存在");
        }
        authorize(projectId, actorId);
        SyncRunView view = syncStore().findRun(id)
                .orElseThrow(() -> new SyncRunNotFoundException("同步 run 不存在"));
        return toResponse(view);
    }

    @Override
    public SyncRunResponse abandonRun(String runId, String principalName) {
        UUID id = parseUuid(runId, FIELD_RUN_ID);
        ObjectId actorId = userDirectory().requireByUsername(principalName).userId();
        ObjectId projectId = projectOfRun(id);
        if (projectId == null) {
            throw new SyncRunNotFoundException("同步 run 不存在");
        }
        authorize(projectId, actorId);
        SyncRunView view = syncStore().abandonRun(id, actorId);
        recordAudit(projectId, actorId, ACTION_RUN_ABANDON, RESOURCE_RUN, runResourceId(id), "RUN_ABANDONED");
        return toResponse(view);
    }

    // ------------------------------------------------------------------
    // 审计（B06/B20）：仅记录资源 ID、项目、主体与结果，不包含请求正文/凭据
    // ------------------------------------------------------------------

    /**
     * 写一条同步域审计事件。AuditSink 或 JdbcTemplate 缺席（无 DB 测试上下文）时跳过；
     * 归属空间查询或写入失败只记 WARN，不阻断/回滚已完成的业务操作。
     */
    private void recordAudit(ObjectId projectId, ObjectId actorId, String action, String resourceType,
            ObjectId resourceId, String reasonCode) {
        AuditSink sink = auditSinkProvider.getIfAvailable();
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        if (sink == null || jdbcTemplate == null) {
            return;
        }
        try {
            List<byte[]> rows = jdbcTemplate.query(SELECT_PROJECT_WORKSPACE,
                    (rs, rowNum) -> rs.getBytes("workspace_id"), projectId.toBytes());
            if (rows.isEmpty() || rows.get(0) == null) {
                log.warn("同步审计缺少项目归属空间，跳过记录 action={} projectId={}", action, projectId.value());
                return;
            }
            ObjectId workspaceId = ObjectId.fromBytes(rows.get(0));
            sink.append(new AuditEvent(UUID.randomUUID(), workspaceId, projectId, SubjectType.USER, actorId,
                    action, resourceType, resourceId, Effect.ALLOW, reasonCode,
                    MDC.get(TraceIdFilter.MDC_KEY), null, null, Instant.now()));
        } catch (RuntimeException e) {
            log.warn("同步审计记录失败，不阻断主流程 action={} projectId={}", action, projectId.value(), e);
        }
    }

    /** runId 作为审计资源 ID；非规范 UUID v4（无法映射为 ObjectId）时留空，不影响审计落库。 */
    private static ObjectId runResourceId(UUID runId) {
        try {
            return ObjectId.fromBytes(uuidBytes(runId));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 主体解析、授权与绑定存在性
    // ------------------------------------------------------------------

    /** 解析提交主体并授权 project.sync（docs/04 §2.2）。守卫缺席（无 DB 测试上下文）时跳过 RBAC。 */
    private ObjectId resolveActorAndAuthorize(ObjectId project, String principalName) {
        ObjectId actorId = userDirectory().requireByUsername(principalName).userId();
        authorize(project, actorId);
        return actorId;
    }

    private void authorize(ObjectId project, ObjectId actorId) {
        ProjectAccessGuard accessGuard = accessGuardProvider.getIfAvailable();
        if (accessGuard != null) {
            accessGuard.authorize(project, actorId, Action.PROJECT_SYNC);
        }
    }

    private ObjectId requireBinding(ObjectId project, ObjectId line, String value) {
        if (value == null) {
            if (syncStore().listBindings(project, line).isEmpty()) {
                throw new SyncBindingNotFoundException("同步绑定不存在，请先建立绑定");
            }
            return null; // 事务内锁定后判断是否有且仅有一个启用绑定
        }
        ObjectId id = parseObjectId(value, FIELD_BINDING_ID);
        syncStore().findBindingById(id)
                .filter(b -> b.projectId().equals(project) && b.lineId().equals(line))
                .orElseThrow(() -> new SyncBindingNotFoundException("同步绑定不存在"));
        return id;
    }

    /** 身份目录与 SyncStore 同条件装配（均依赖 JdbcTemplate），缺席即装配错误。 */
    private UserDirectory userDirectory() {
        UserDirectory directory = userDirectoryProvider.getIfAvailable();
        if (directory == null) {
            throw new IllegalStateException("UserDirectory 未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        return directory;
    }

    private SyncStore syncStore() {
        SyncStore store = syncStoreProvider.getIfAvailable();
        if (store == null) {
            throw new IllegalStateException("SyncStore 未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        return store;
    }

    /** 读取协作线现行活动对象；RevisionStore 缺席（无 DB 测试上下文）时按空集处理。 */
    private List<StoredObject> loadExisting(ObjectId project, ObjectId line, List<ChangeOp> ops) {
        RevisionStore revisionStore = revisionStoreProvider.getIfAvailable();
        return revisionStore == null || ops.isEmpty() ? List.of()
                : List.copyOf(ChangeServiceImpl.loadRelevant(revisionStore, project, line, ops).values());
    }

    /** run → 项目反查；JdbcTemplate 缺席或查不到返回 null（统一 404）。 */
    private ObjectId projectOfRun(UUID runId) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            return null;
        }
        List<byte[]> rows = jdbcTemplate.query(SELECT_RUN_PROJECT,
                (rs, rowNum) -> rs.getBytes("project_id"), uuidBytes(runId));
        return rows.isEmpty() || rows.get(0) == null ? null : ObjectId.fromBytes(rows.get(0));
    }

    // ------------------------------------------------------------------
    // 字段级权限与最终对象集业务校验
    // ------------------------------------------------------------------

    /**
     * 字段级写权限：contract 与 manual / test 分开授权，禁止通过更新整个 JSON 绕过字段权限。
     * 若本次操作新增、修改、删除或覆盖人工说明字段（manual / document）或样例测试字段
     * （examples、tests、example/test/scenario），分别要求 manual.write / test.write。与现行对象
     * 逐字段比较：仅原样携带未改动的 manual 字段不额外要求 manual.write。守卫缺席时跳过。
     */
    private static void authorizeFieldWrites(List<ChangeOp> ops, ObjectId project, ObjectId actorId,
            ProjectAccessGuard accessGuard, List<StoredObject> existing) {
        if (accessGuard == null || ops.isEmpty()) {
            return;
        }
        Map<ObjectId, StoredObject> oldById = new HashMap<>();
        for (StoredObject stored : existing) {
            oldById.put(stored.id(), stored);
        }
        boolean manualRequired = false;
        boolean testRequired = false;
        for (ChangeOp op : ops) {
            if (op instanceof ChangeOp.Upsert upsert) {
                IrObject candidate = upsert.object();
                StoredObject old = oldById.get(candidate.id());
                manualRequired |= requiresManualWrite(candidate, old);
                testRequired |= requiresTestWrite(candidate, old);
            } else if (op instanceof ChangeOp.Delete delete) {
                StoredObject old = oldById.get(delete.objectId());
                if (old != null) {
                    manualRequired |= hasManualContent(old.kind(), old.payload());
                    testRequired |= hasTestContent(old.kind(), old.payload());
                }
            }
        }
        if (manualRequired) {
            accessGuard.authorize(project, actorId, Action.MANUAL_WRITE);
        }
        if (testRequired) {
            accessGuard.authorize(project, actorId, Action.TEST_WRITE);
        }
    }

    private static boolean requiresManualWrite(IrObject candidate, StoredObject old) {
        if (MANUAL_KINDS.contains(candidate.kind()) || (old != null && MANUAL_KINDS.contains(old.kind()))) {
            return old == null || old.kind() != candidate.kind() || !old.payload().equals(candidate.payload());
        }
        return fieldGroupChanged(candidate.payload(), old == null ? null : old.payload(), MANUAL_KEYS);
    }

    private static boolean requiresTestWrite(IrObject candidate, StoredObject old) {
        if (TEST_KINDS.contains(candidate.kind()) || (old != null && TEST_KINDS.contains(old.kind()))) {
            return old == null || old.kind() != candidate.kind() || !old.payload().equals(candidate.payload());
        }
        return fieldGroupChanged(candidate.payload(), old == null ? null : old.payload(), TEST_KEYS);
    }

    private static boolean fieldGroupChanged(ObjectNode candidate, ObjectNode old, Set<String> keys) {
        for (String key : keys) {
            JsonNode next = candidate.get(key);
            JsonNode previous = old == null ? null : old.get(key);
            if (!Objects.equals(next, previous)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasManualContent(ObjectKind kind, ObjectNode payload) {
        return MANUAL_KINDS.contains(kind) || hasNonEmptyValue(payload, MANUAL_KEYS);
    }

    private static boolean hasTestContent(ObjectKind kind, ObjectNode payload) {
        return TEST_KINDS.contains(kind) || hasNonEmptyValue(payload, TEST_KEYS);
    }

    private static boolean hasNonEmptyValue(ObjectNode payload, Set<String> keys) {
        for (String key : keys) {
            JsonNode value = payload.get(key);
            if (value == null || value.isNull()) {
                continue;
            }
            if (value.isTextual()) {
                if (!value.textValue().isBlank()) {
                    return true;
                }
            } else if (value.isArray() || value.isObject()) {
                if (!value.isEmpty()) {
                    return true;
                }
            } else {
                return true;
            }
        }
        return false;
    }

    /**
     * 对最终对象集做基本业务校验（先合并全部操作再校验，批内父子顺序不影响结论）：
     * parentId 必须存在且为 FOLDER、无环、SETTINGS 至多一个、OPERATION 必有 contract.method 与
     * 以 "/" 开头的 contract.path。失败抛 {@link ChangeValidationException}（422）。
     */
    private static void validateObjectSet(List<ChangeOp> ops, List<StoredObject> existing) {
        // P1-01：同步入口复用与普通变更/导入相同的最终对象集校验，避免两套规则漂移
        Map<ObjectId, StoredObject> existingById = new LinkedHashMap<>();
        for (StoredObject stored : existing) {
            existingById.put(stored.id(), stored);
        }
        ObjectSetValidator.validate(existingById, ops);
    }

    // ------------------------------------------------------------------
    // 操作与冲突登记解析（口径与 ChangeServiceImpl 一致：非法输入 422）
    // ------------------------------------------------------------------

    private static List<ChangeOp> buildOps(List<ChangeItemDto> items) {
        List<ChangeOp> ops = new ArrayList<>(items.size());
        Set<ObjectId> seen = new HashSet<>();
        for (int i = 0; i < items.size(); i++) {
            ChangeOp op = buildOp(items.get(i), FIELD_CHANGES + "[" + i + "]");
            ObjectId objectId = op instanceof ChangeOp.Upsert upsert ? upsert.object().id()
                    : ((ChangeOp.Delete) op).objectId();
            // 同一命令内重复操作同一对象会在 object_version 主键上冲突，在入口拒绝
            if (!seen.add(objectId)) {
                throw new ChangeValidationException(FIELD_CHANGES + "[" + i + "]",
                        "同一请求中对象 " + objectId.value() + " 出现多次");
            }
            ops.add(op);
        }
        return ops;
    }

    private static ChangeOp buildOp(ChangeItemDto item, String field) {
        Sha256Digest ifDigest = parseIfDigest(item.ifDigest(), field);
        if (ChangeItemDto.OP_UPSERT.equals(item.op())) {
            return new ChangeOp.Upsert(parseUpsertObject(item, field), ifDigest);
        }
        if (ChangeItemDto.OP_DELETE.equals(item.op())) {
            return new ChangeOp.Delete(parseDeleteTarget(item, field), ifDigest);
        }
        throw new ChangeValidationException(field + "." + FIELD_OP, "op 只接受 upsert 或 delete");
    }

    private static Sha256Digest parseIfDigest(String ifDigest, String field) {
        if (ifDigest == null || ifDigest.isBlank()) {
            return null;
        }
        try {
            return Sha256Digest.ofHex(ifDigest);
        } catch (IllegalArgumentException e) {
            throw new ChangeValidationException(field + "." + FIELD_IF_DIGEST, MESSAGE_NOT_DIGEST);
        }
    }

    private static IrObject parseUpsertObject(ChangeItemDto item, String field) {
        if (item.object() == null || !item.object().isObject()) {
            throw new ChangeValidationException(field + "." + FIELD_OBJECT, "必须是 JSON 对象");
        }
        try {
            return IrObjectMapper.fromFlat((ObjectNode) item.object());
        } catch (InvalidIrException e) {
            throw new ChangeValidationException(field + "." + FIELD_OBJECT + "." + e.field(), e.reason());
        }
    }

    private static ObjectId parseDeleteTarget(ChangeItemDto item, String field) {
        String id = item.id();
        if (id == null || id.isBlank()) {
            throw new ChangeValidationException(field + "." + FIELD_ID, "删除操作必须提供对象 ID");
        }
        try {
            return ObjectId.of(id);
        } catch (IllegalArgumentException e) {
            throw new ChangeValidationException(field + "." + FIELD_ID, MESSAGE_NOT_UUID);
        }
    }

    private static List<SyncConflictRecord> buildConflicts(List<SyncConflictItemDto> items) {
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        List<SyncConflictRecord> conflicts = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            conflicts.add(buildConflict(items.get(i), FIELD_CONFLICTS + "[" + i + "]"));
        }
        return List.copyOf(conflicts);
    }

    private static SyncConflictRecord buildConflict(SyncConflictItemDto item, String field) {
        ObjectId objectId = parseObjectId(item.objectId(), field + ".objectId");
        String resolution = item.resolution() == null ? "" : item.resolution();
        if (!RESOLUTIONS.contains(resolution)) {
            throw new ChangeValidationException(field + "." + FIELD_RESOLUTION,
                    "resolution 只接受 kept_local、kept_remote 或 manual");
        }
        return new SyncConflictRecord(objectId,
                item.pointer() == null ? "" : item.pointer(),
                parseOptionalDigest(item.baseDigest(), field + ".baseDigest"),
                parseOptionalDigest(item.localDigest(), field + ".localDigest"),
                parseOptionalDigest(item.remoteDigest(), field + ".remoteDigest"),
                resolution, item.resolver());
    }

    private static Sha256Digest parseOptionalDigest(String hex, String field) {
        if (hex == null || hex.isBlank()) {
            return null;
        }
        try {
            return Sha256Digest.ofHex(hex);
        } catch (IllegalArgumentException e) {
            throw new ChangeValidationException(field, MESSAGE_NOT_DIGEST);
        }
    }

    // ------------------------------------------------------------------
    // 参数解析与视图映射
    // ------------------------------------------------------------------

    private static ObjectId parseObjectId(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new ChangeValidationException(field, MESSAGE_NOT_UUID);
        }
        try {
            return ObjectId.of(value);
        } catch (IllegalArgumentException e) {
            throw new ChangeValidationException(field, MESSAGE_NOT_UUID);
        }
    }

    private static UUID parseUuid(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new ChangeValidationException(field, "必须是 UUID");
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new ChangeValidationException(field, "必须是合法的 UUID");
        }
    }

    private static Sha256Digest parseDigest(String hex, String field) {
        if (hex == null || hex.isBlank()) {
            throw new ChangeValidationException(field, MESSAGE_NOT_DIGEST);
        }
        try {
            return Sha256Digest.ofHex(hex);
        } catch (IllegalArgumentException e) {
            throw new ChangeValidationException(field, MESSAGE_NOT_DIGEST);
        }
    }

    private static String normalize(String value) {
        return value == null ? "" : value;
    }

    /** UUID 按 BINARY(16) 大端存储，与 ObjectId.toBytes 的字节序一致。 */
    private static byte[] uuidBytes(UUID uuid) {
        return java.nio.ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }

    private static SyncBindingResponse toResponse(SyncBinding binding) {
        return new SyncBindingResponse(binding.projectId().value(), binding.lineId().value(),
                binding.ref(), binding.subdir(), binding.baseRev(), binding.baseHead(),
                binding.baseRoot().toHex(), binding.generation(),
                binding.id() == null ? null : binding.id().value(), binding.disabled());
    }

    private static SyncPlanResponse toResponse(SyncPlan plan) {
        List<SyncPlanChangeDto> changes = plan.changes().stream().map(SyncServiceImpl::toChange).toList();
        return new SyncPlanResponse(plan.bindingId().value(), plan.planToken(), plan.baseRev(), plan.baseRoot().toHex(),
                plan.remoteRev(), plan.remoteRoot().toHex(), plan.generation(), changes);
    }

    /** payload 以扁平形态返回（与版本落库同形），墓碑为 null。 */
    private static SyncPlanChangeDto toChange(SyncObjectChange change) {
        return new SyncPlanChangeDto(change.objectId().value(), change.kind().code(),
                change.parentId() == null ? null : change.parentId().value(), change.orderKey(),
                change.deleted(), change.digest().toHex(), change.payload());
    }

    private static SyncRunResponse toResponse(SyncRunView view) {
        return new SyncRunResponse(view.runId().toString(), view.state().name(), view.expectedRev(),
                view.localHead(), view.resultRev(),
                view.resultRoot() == null ? null : view.resultRoot().toHex(),
                view.resultHead(), view.error(), recoveryMessage(view), view.bindingId().value());
    }

    /** 崩溃恢复指引：根据 run 状态告知客户端下一步（重试 apply / 直接 ACK / 重新 plan）。 */
    private static String recoveryMessage(SyncRunView view) {
        return switch (view.state()) {
            case PLANNED -> "run 已受理但尚未落库，请使用相同 runId 与相同输入重试 apply";
            case DB_APPLIED -> "变更已落库，请直接调用 ACK 确认（rev=" + view.resultRev()
                    + "，rootHash=" + (view.resultRoot() == null ? null : view.resultRoot().toHex()) + "）";
            case ACKED -> "run 已确认，绑定基线已推进";
            case ABANDONED -> "run 已放弃，请重新 plan 并使用新的 runId";
            case FAILED -> "run 已失败，请重新 plan";
        };
    }
}
