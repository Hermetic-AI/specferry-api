package io.specferry.apps.server.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.apps.server.SpecFerryProperties;
import io.specferry.apps.server.api.dto.ChangeItemDto;
import io.specferry.apps.server.api.dto.ChangeRequestDto;
import io.specferry.apps.server.api.dto.ChangeResponse;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.metrics.SpecFerryMetrics;
import io.specferry.apps.server.service.ChangeService;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.core.model.CanonicalJson;
import io.specferry.core.model.InvalidIrException;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.IrObjectMapper;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.ChangeCommand;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.ChangeResult;
import io.specferry.core.model.revision.LineHead;
import io.specferry.core.model.revision.ReplayedChange;
import io.specferry.core.model.revision.RevisionConflict;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.model.revision.StoredObject;
import io.specferry.core.policy.Action;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 变更提交服务实现：docs/01 §4「唯一写入口」。
 *
 * <p>把 HTTP 请求翻译为 {@link ChangeCommand}：解析路径与幂等键、构建 {@link ChangeOp}、
 * 计算请求语义摘要 {@code inputHash}，幂等重试在调用存储之前判定（同键同体返回原 revision，
 * 同键异体抛 {@link RevisionConflict}）；水位与摘要前置条件由 {@code RevisionStore.apply} 在
 * 单个事务内原子校验。
 *
 * <p>提交主体与 RBAC（docs/04 §2–§3）：{@code principalName} 经 {@link UserDirectory} 解析为
 * identity 表中的真实用户 ID 作为 {@code actorId}；调用存储之前经 {@link ProjectAccessGuard}
 * 重新授权 {@code contract.write}，拒绝抛 {@code AccessDeniedException}（403）。两者与
 * {@link RevisionStore} 同样经 {@link ObjectProvider} 延迟解析——守卫缺席时跳过 RBAC
 * （仅供无 DB 且只装配 mock 存储的测试上下文），身份目录缺席则是装配错误，直接报错。
 */
@Service
public class ChangeServiceImpl implements ChangeService {

    private static final String FIELD_PROJECT_ID = "projectId";
    private static final String FIELD_LINE_ID = "lineId";
    private static final String FIELD_IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final String FIELD_EXPECTED_REV = "expectedRev";
    private static final String FIELD_CHANGES = "changes";
    private static final String FIELD_OP = "op";
    private static final String FIELD_OBJECT = "object";
    private static final String FIELD_ID = "id";
    private static final String FIELD_IF_DIGEST = "ifDigest";

    private static final String MESSAGE_NOT_UUID = "必须是规范形式的 UUID v4";
    private static final String MESSAGE_IF_DIGEST_INVALID = "必须是 64 位十六进制字符串";

    /** 人工说明字段组（需 manual.write）：operation 的 manual 与 document 对象正文。 */
    private static final Set<String> MANUAL_KEYS = Set.of("manual");
    private static final Set<ObjectKind> MANUAL_KINDS = Set.of(ObjectKind.DOCUMENT);
    /** 样例与测试字段组（需 test.write）：examples/tests 字段与 example/test/scenario 对象。 */
    private static final Set<String> TEST_KEYS = Set.of("examples", "tests");
    private static final Set<ObjectKind> TEST_KINDS = Set.of(ObjectKind.EXAMPLE, ObjectKind.TEST, ObjectKind.SCENARIO);

    private final ObjectProvider<RevisionStore> revisionStoreProvider;
    private final ObjectProvider<UserDirectory> userDirectoryProvider;
    private final ObjectProvider<ProjectAccessGuard> accessGuardProvider;
    private final ObjectMapper objectMapper;
    private final SpecFerryProperties.Limits limits;

    /** 兼容旧构造（测试直接构造）：限额使用默认值。 */
    public ChangeServiceImpl(ObjectProvider<RevisionStore> revisionStoreProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider, ObjectMapper objectMapper) {
        this(revisionStoreProvider, userDirectoryProvider, accessGuardProvider, objectMapper,
                SpecFerryProperties.Limits.defaults());
    }

    @Autowired
    public ChangeServiceImpl(ObjectProvider<RevisionStore> revisionStoreProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider, ObjectMapper objectMapper,
            SpecFerryProperties properties) {
        this(revisionStoreProvider, userDirectoryProvider, accessGuardProvider, objectMapper,
                properties == null || properties.limits() == null
                        ? SpecFerryProperties.Limits.defaults()
                        : properties.limits());
    }

    /** 直接注入限额（单元测试用）。 */
    public ChangeServiceImpl(ObjectProvider<RevisionStore> revisionStoreProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider, ObjectMapper objectMapper,
            SpecFerryProperties.Limits limits) {
        this.revisionStoreProvider = revisionStoreProvider;
        this.userDirectoryProvider = userDirectoryProvider;
        this.accessGuardProvider = accessGuardProvider;
        this.objectMapper = objectMapper;
        this.limits = limits == null ? SpecFerryProperties.Limits.defaults() : limits;
    }

    @Override
    public ChangeResponse submit(String projectId, String lineId, String idempotencyKey, ChangeRequestDto request,
            String principalName) {
        if (request.expectedRev() == null) {
            throw new ChangeValidationException(FIELD_EXPECTED_REV, "expectedRev 不能为空");
        }
        requireChangesWithinLimits(request.changes());
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId line = parseObjectId(lineId, FIELD_LINE_ID);
        UUID key = parseIdempotencyKey(idempotencyKey);
        // docs/04 §2：提交主体按登录名解析为 identity 表中的真实用户 ID（占位派生已移除）
        ObjectId actorId = userDirectory().requireByUsername(principalName).userId();
        // docs/04 §2.2：写请求提交前重新授权 contract.write。守卫缺席（无 DB 测试上下文）时跳过 RBAC
        ProjectAccessGuard accessGuard = accessGuardProvider.getIfAvailable();
        if (accessGuard != null) {
            accessGuard.checkContractWrite(project, actorId);
        }
        List<ChangeOp> ops = buildOps(request.changes());
        Sha256Digest inputHash = inputHash(request);

        RevisionStore store = revisionStoreProvider.getObject();
        // P0-02：幂等回放必须在读取当前对象集/字段权限/业务校验之前判定，
        // 保证同键同体重试只返回历史结果，不因当前状态漂移或权限变化被重新计算/拒绝。
        Optional<ReplayedChange> replayed;
        try {
            replayed = store.findByIdemKey(project, line, actorId, key);
            if (replayed.isPresent()) {
                return replay(replayed.get(), inputHash, store, project, line);
            }
        } catch (RevisionConflict e) {
            SpecFerryMetrics.recordRevisionConflict();
            throw e;
        }
        Map<ObjectId, StoredObject> existing = loadRelevant(store, project, line, ops);
        // docs/04 §2：contract 与 manual / test 分开授权，禁止通过更新整个 JSON 绕过字段权限
        authorizeFieldWrites(ops, existing, project, actorId, accessGuard);
        // P1-01：按整批操作后的最终活动对象集校验父子/成环/单例/HTTP 必填字段
        ObjectSetValidator.validate(existing, ops);
        ChangeResult result;
        try {
            result = store.apply(
                    new ChangeCommand(project, line, actorId, key, request.expectedRev(), inputHash, ops));
        } catch (RevisionConflict e) {
            SpecFerryMetrics.recordRevisionConflict();
            throw e;
        }
        if (!result.replay()) {
            SpecFerryMetrics.recordRevisionCommitted();
        }
        return submitted(result, store, project, line);
    }

    /** P1-07：单次提交的操作条数限额（非空、不超过 maxChanges）。 */
    private void requireChangesWithinLimits(List<ChangeItemDto> changes) {
        if (changes == null || changes.isEmpty()) {
            throw new ChangeValidationException(FIELD_CHANGES, "changes 不能为空");
        }
        if (changes.size() > limits.maxChanges()) {
            throw new ChangeValidationException(FIELD_CHANGES,
                    "单次提交最多 " + limits.maxChanges() + " 条操作，当前 " + changes.size() + " 条");
        }
    }

    /** 读取协作线当前活动对象并建索引；空线或 mock 存储返回空集合。 */
    static Map<ObjectId, StoredObject> loadExisting(RevisionStore store, ObjectId project, ObjectId line) {
        Map<ObjectId, StoredObject> existing = new LinkedHashMap<>();
        List<StoredObject> loaded = store.loadAll(project, line);
        if (loaded != null) {
            for (StoredObject stored : loaded) {
                existing.put(stored.id(), stored);
            }
        }
        return existing;
    }

    /**
     * P2-07：按本次操作涉及的对象增量读取旧对象，避免每次写入 loadAll 整条协作线。
     *
     * <p>需要覆盖的关联关系：操作目标旧对象（摘要/字段权限）、既有 SETTINGS（单例校验）、
     * 被删除目录的直接子对象（删除引用校验）以及目标对象的祖先链（父类型/成环校验）。
     * 若存储实现未下推批量读取（测试 mock 返回 null），回退到一次全量读取以保持兼容。
     */
    static Map<ObjectId, StoredObject> loadRelevant(RevisionStore store, ObjectId project, ObjectId line,
            List<ChangeOp> ops) {
        Map<ObjectId, StoredObject> existing = new LinkedHashMap<>();
        Set<ObjectId> opIds = new java.util.LinkedHashSet<>();
        Map<ObjectId, IrObject> upserted = new LinkedHashMap<>();
        for (ChangeOp op : ops) {
            if (op instanceof ChangeOp.Upsert upsert) {
                opIds.add(upsert.object().id());
                upserted.put(upsert.object().id(), upsert.object());
            } else if (op instanceof ChangeOp.Delete delete) {
                opIds.add(delete.objectId());
            }
        }
        List<StoredObject> loaded = store.loadByIds(project, line, opIds);
        if (loaded == null) {
            return loadExisting(store, project, line);
        }
        // A renamed or removed schema can be referenced by any operation or other schema.
        if (loaded.stream().anyMatch(o -> o.kind() == ObjectKind.SCHEMA)
                || upserted.values().stream().anyMatch(o -> o.kind() == ObjectKind.SCHEMA)) {
            return loadExisting(store, project, line);
        }
        loaded.forEach(o -> existing.put(o.id(), o));
        List<StoredObject> settings = store.loadByKind(project, line, ObjectKind.SETTINGS);
        if (settings != null) {
            settings.forEach(o -> existing.put(o.id(), o));
        }
        Set<ObjectId> deletedIds = new java.util.LinkedHashSet<>();
        for (ChangeOp op : ops) {
            if (op instanceof ChangeOp.Delete delete) {
                deletedIds.add(delete.objectId());
            }
        }
        // 目录改类型也会使原有父子关系失效。按整批操作的最终状态校验，允许同时迁走子项。
        Set<ObjectId> affectedParents = new java.util.LinkedHashSet<>(deletedIds);
        upserted.forEach((id, candidate) -> {
            StoredObject old = existing.get(id);
            if (old != null && old.kind() == ObjectKind.FOLDER && candidate.kind() != ObjectKind.FOLDER) {
                affectedParents.add(id);
            }
        });
        if (!affectedParents.isEmpty()) {
            List<StoredObject> children = store.loadChildren(project, line, affectedParents);
            if (children != null) {
                children.forEach(o -> existing.put(o.id(), o));
            }
        }
        // 沿父链补齐祖先对象（最多 64 层；异常深链回退全量读取）
        for (int depth = 0; depth < 64; depth++) {
            Set<ObjectId> missingParents = new java.util.LinkedHashSet<>();
            for (StoredObject stored : existing.values()) {
                ObjectId parent = stored.parentId();
                if (parent != null && !existing.containsKey(parent) && !upserted.containsKey(parent)
                        && !deletedIds.contains(parent)) {
                    missingParents.add(parent);
                }
            }
            for (IrObject candidate : upserted.values()) {
                ObjectId parent = candidate.parentId();
                if (parent != null && !existing.containsKey(parent) && !upserted.containsKey(parent)
                        && !deletedIds.contains(parent)) {
                    missingParents.add(parent);
                }
            }
            if (missingParents.isEmpty()) {
                return existing;
            }
            List<StoredObject> parents = store.loadByIds(project, line, missingParents);
            if (parents == null || parents.isEmpty()) {
                return existing;
            }
            int before = existing.size();
            parents.forEach(o -> existing.put(o.id(), o));
            if (existing.size() == before) {
                return existing;
            }
        }
        return loadExisting(store, project, line);
    }

    /**
     * 字段级写权限：contract.write 已在前置校验；若本次操作新增、修改、删除或覆盖
     * 人工说明字段（manual / document）或样例测试字段（examples、tests、example/test/scenario），
     * 分别要求 manual.write / test.write。与当前对象逐字段比较：仅原样携带未改动的
     * manual 字段不额外要求 manual.write，避免更新契约字段时被迫扩大授权。
     * 守卫缺席（无 DB 测试上下文）时跳过。OpenAPI 导入复用同一判断口径。
     */
    static void authorizeFieldWrites(List<ChangeOp> ops, Map<ObjectId, StoredObject> existing, ObjectId project,
            ObjectId actorId, ProjectAccessGuard accessGuard) {
        if (accessGuard == null || ops == null || ops.isEmpty()) {
            return;
        }
        boolean manualRequired = false;
        boolean testRequired = false;
        for (ChangeOp op : ops) {
            if (op instanceof ChangeOp.Upsert upsert) {
                IrObject candidate = upsert.object();
                StoredObject old = existing.get(candidate.id());
                manualRequired |= requiresManualWrite(candidate, old);
                testRequired |= requiresTestWrite(candidate, old);
            } else if (op instanceof ChangeOp.Delete delete) {
                StoredObject old = existing.get(delete.objectId());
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

    /** 身份目录与 RevisionStore 同条件装配（均依赖 JdbcTemplate），缺席即装配错误。 */
    private UserDirectory userDirectory() {
        UserDirectory directory = userDirectoryProvider.getIfAvailable();
        if (directory == null) {
            throw new IllegalStateException("UserDirectory 未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        return directory;
    }

    /** 新提交（或存储内重放）的响应：提交版本字段取存储结果，当前版本字段取响应时水位。 */
    private static ChangeResponse submitted(ChangeResult result, RevisionStore store, ObjectId project, ObjectId line) {
        Optional<LineHead> head = store.head(project, line);
        long currentRev = head.map(LineHead::rev).orElse(result.rev());
        String currentRootHash = head.map(lineHead -> lineHead.rootHash().toHex())
                .orElseGet(() -> result.rootHash().toHex());
        return new ChangeResponse(result.rev(), result.rootHash().toHex(), result.replay(),
                currentRev, currentRootHash);
    }

    /**
     * 同键同体：返回原 revision 与原提交根摘要（不再用当前 head 覆盖）；同键异体：冲突。
     * 仅当历史记录缺少根摘要（旧数据/兼容构造）时回退到当前水位或空线根。
     */
    private static ChangeResponse replay(
            ReplayedChange previous, Sha256Digest inputHash, RevisionStore store, ObjectId project, ObjectId line) {
        if (!previous.inputHash().equals(inputHash)) {
            throw new RevisionConflict(RevisionConflict.Reason.IDEM_KEY_CONFLICT, null, -1);
        }
        Optional<LineHead> head = store.head(project, line);
        Sha256Digest submittedRoot = previous.rootHash() != null
                ? previous.rootHash()
                : head.map(LineHead::rootHash).orElseGet(ObjectDigest::emptyRoot);
        long currentRev = head.map(LineHead::rev).orElse(previous.rev());
        String currentRootHash = head.map(lineHead -> lineHead.rootHash().toHex())
                .orElseGet(submittedRoot::toHex);
        return new ChangeResponse(previous.rev(), submittedRoot.toHex(), true, currentRev, currentRootHash);
    }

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

    private static UUID parseIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ChangeValidationException(FIELD_IDEMPOTENCY_KEY, "必须是 UUID");
        }
        try {
            return UUID.fromString(idempotencyKey);
        } catch (IllegalArgumentException e) {
            throw new ChangeValidationException(FIELD_IDEMPOTENCY_KEY, "必须是合法的 UUID");
        }
    }

    private List<ChangeOp> buildOps(List<ChangeItemDto> items) {
        List<ChangeOp> ops = new ArrayList<>(items.size());
        Set<ObjectId> seen = new HashSet<>();
        for (int i = 0; i < items.size(); i++) {
            String field = FIELD_CHANGES + "[" + i + "]";
            requireObjectWithinLimits(items.get(i), field);
            ChangeOp op = buildOp(items.get(i), field);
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

    /** P1-07：单个 Upsert 对象序列化后的字节数上限（Delete 不携带对象，不参与计算）。 */
    private void requireObjectWithinLimits(ChangeItemDto item, String field) {
        if (!ChangeItemDto.OP_UPSERT.equals(item.op()) || item.object() == null || !item.object().isObject()) {
            return;
        }
        long bytes = serializedSize(item.object());
        if (bytes > limits.maxObjectBytes()) {
            throw new ChangeValidationException(field + "." + FIELD_OBJECT,
                    "对象序列化后大小 " + bytes + " 字节超过单对象上限 " + limits.maxObjectBytes() + " 字节");
        }
    }

    private long serializedSize(JsonNode node) {
        try {
            return objectMapper.writeValueAsBytes(node).length;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("对象序列化失败", e);
        }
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
            throw new ChangeValidationException(field + "." + FIELD_IF_DIGEST, MESSAGE_IF_DIGEST_INVALID);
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

    /**
     * 计算请求语义摘要：只保留 {@code expectedRev} 与每个操作的 {@code op + object|id + ifDigest}
     * （请求里的冗余形态一律丢弃），经 {@link CanonicalJson} 规范化后取 SHA-256；
     * 同一语义请求必得同一摘要，用于幂等「同键同体 / 同键异体」判定（docs/01 §4）。
     */
    private Sha256Digest inputHash(ChangeRequestDto request) {
        ObjectNode semantic = objectMapper.createObjectNode();
        semantic.put(FIELD_EXPECTED_REV, request.expectedRev());
        ArrayNode changes = semantic.putArray(FIELD_CHANGES);
        for (ChangeItemDto item : request.changes()) {
            ObjectNode node = changes.addObject();
            node.put(FIELD_OP, item.op());
            if (ChangeItemDto.OP_UPSERT.equals(item.op()) && item.object() != null) {
                node.set(FIELD_OBJECT, item.object());
            } else if (ChangeItemDto.OP_DELETE.equals(item.op()) && item.id() != null) {
                node.put(FIELD_ID, item.id());
            }
            if (item.ifDigest() != null && !item.ifDigest().isBlank()) {
                node.put(FIELD_IF_DIGEST, item.ifDigest());
            }
        }
        return Sha256Digest.of(CanonicalJson.canonicalize(semantic));
    }
}
