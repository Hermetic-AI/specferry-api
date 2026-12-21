package io.specferry.apps.server.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.specferry.apps.server.api.dto.ImportOpenApiResponse;
import io.specferry.apps.server.api.dto.LossView;
import io.specferry.apps.server.api.dto.OpenApiExportFile;
import io.specferry.apps.server.api.dto.OpenApiExportPreview;
import io.specferry.apps.server.SpecFerryProperties;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.metrics.SpecFerryMetrics;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.ImportExportService;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.ChangeCommand;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.ChangeResult;
import io.specferry.core.model.revision.LineHead;
import io.specferry.core.model.revision.LineNotFoundException;
import io.specferry.core.model.revision.ReplayedChange;
import io.specferry.core.model.revision.RevisionConflict;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.model.revision.StoredObject;
import io.specferry.tooling.formats.ImportLoss;
import io.specferry.tooling.formats.OpenApiCodec;
import io.specferry.tooling.formats.OpenApiExport;
import io.specferry.tooling.formats.OpenApiExporter;
import io.specferry.tooling.formats.OpenApiImport;
import io.specferry.tooling.formats.OpenApiParseException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * OpenAPI 导入导出服务实现。
 *
 * <p>导入（P0-01）：probe/decode（tooling:formats）→ 与目标线现有活动对象做稳定身份合并：
 * settings 单例复用现有 ID、folder 按 payload.name、operation 优先 payload.provenance.key
 * 其次 contract.method+path、schema 按 payload.name；候选 ID 重映射到既有 ID（含 folder
 * parentId），新对象保留新 ID；既有对象按 {@link OpenApiMergePolicy} 保留执行配置与本地内容；仅对最终 payload/parentId/
 * orderKey/kind 有变化的对象生成 Upsert，内容一致则跳过（同文档新键重导不增版，noop=true）。
 * blocked 级损失默认拒绝（422），{@code allowLossy=true} 时允许并 warning；preview 复用同一
 * 合并计划但不写库。导入同样做最终对象集业务校验（{@link ObjectSetValidator}）与
 * manual/test 字段权限检查（复用 {@link ChangeServiceImpl} 的判断口径）。
 *
 * <p>请求语义摘要取原始文档字节的 SHA-256，幂等键相同 + 文档相同 → 重放原 rev/root，
 * 不同 → 冲突。
 *
 * <p>授权与存储均经 {@link ObjectProvider} 延迟解析（对齐 {@code ChangeServiceImpl}）：
 * 守卫缺席（无 DB 且只装配 mock 存储的测试上下文）时跳过 RBAC，身份目录缺席是装配错误。
 */
@Service
public class ImportExportServiceImpl implements ImportExportService {

    private static final String FIELD_PROJECT_ID = "projectId";
    private static final String FIELD_LINE_ID = "lineId";
    private static final String FIELD_IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final String FIELD_DOCUMENT = "document";
    private static final String FIELD_FORMAT = "format";
    private static final String FIELD_LOSSES = "losses";
    private static final String FIELD_CONFLICTS = "conflicts";

    private static final String MESSAGE_NOT_UUID = "必须是规范形式的 UUID v4";

    private static final String FORMAT_JSON = "json";
    private static final String FORMAT_YAML = "yaml";

    private static final String EXPORT_FILENAME_JSON = "openapi.json";
    private static final String EXPORT_FILENAME_YAML = "openapi.yaml";

    private static final String CONTENT_TYPE_JSON = MediaType.APPLICATION_JSON_VALUE;
    private static final String CONTENT_TYPE_YAML = "application/yaml";

    private static final String ACTION_ADD = "add";
    private static final String ACTION_UPDATE = "update";
    private static final String ACTION_KEEP = "keep";

    private static final String REASON_AMBIGUOUS_SETTINGS = "AMBIGUOUS_SETTINGS_MATCH";
    private static final String REASON_AMBIGUOUS_FOLDER = "AMBIGUOUS_FOLDER_MATCH";
    private static final String REASON_AMBIGUOUS_OPERATION = "AMBIGUOUS_OPERATION_MATCH";
    private static final String REASON_AMBIGUOUS_SCHEMA = "AMBIGUOUS_SCHEMA_MATCH";
    private static final String REASON_TARGET_COLLISION = "TARGET_ID_COLLISION";
    private static final String REASON_VALIDATION_FAILED = "VALIDATION_FAILED";

    /** blocked 级损失在 allowLossy=true 时的提示模板。 */
    private static final String WARNING_BLOCKED_LOSSES = "文档包含 %d 条阻断级损失（severity=blocked），"
            + "因 allowLossy=true 仍完成本次导入，请核对响应 losses 中的 blocked 条目";

    private static final String WARNING_BLOCKED_REPLAY = "文档包含 %d 条阻断级损失（severity=blocked），"
            + "本次为幂等重放，按原提交结果返回，请核对响应 losses 中的 blocked 条目";

    private static final String WARNING_PREVIEW_BLOCKED = "文档包含 %d 条阻断级损失（severity=blocked），"
            + "默认拒绝导入；如需强制导入请设置 allowLossy=true，请核对 losses 中的 blocked 条目";

    /** 对象大小限额计算用（只写 JSON 树，不参与格式输出）。 */
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    private final ObjectProvider<RevisionStore> revisionStoreProvider;
    private final ObjectProvider<UserDirectory> userDirectoryProvider;
    private final ObjectProvider<ProjectAccessGuard> accessGuardProvider;
    private final SpecFerryProperties.Limits limits;

    /**
     * format=yaml 的输出器（默认写法）；JSON 输出走 {@link OpenApiCodec#toJsonString} 的
     * 确定性序列化，P0 只保 JSON 稳定输出。
     */
    private final ObjectMapper yamlMapper = new YAMLMapper();

    /** 兼容旧构造（测试直接构造）：限额使用默认值。 */
    public ImportExportServiceImpl(ObjectProvider<RevisionStore> revisionStoreProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider) {
        this(revisionStoreProvider, userDirectoryProvider, accessGuardProvider,
                SpecFerryProperties.Limits.defaults());
    }

    @Autowired
    public ImportExportServiceImpl(ObjectProvider<RevisionStore> revisionStoreProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider, SpecFerryProperties properties) {
        this(revisionStoreProvider, userDirectoryProvider, accessGuardProvider,
                properties == null || properties.limits() == null
                        ? SpecFerryProperties.Limits.defaults()
                        : properties.limits());
    }

    /** 直接注入限额（单元测试用）。 */
    public ImportExportServiceImpl(ObjectProvider<RevisionStore> revisionStoreProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider, SpecFerryProperties.Limits limits) {
        this.revisionStoreProvider = revisionStoreProvider;
        this.userDirectoryProvider = userDirectoryProvider;
        this.accessGuardProvider = accessGuardProvider;
        this.limits = limits == null ? SpecFerryProperties.Limits.defaults() : limits;
    }

    @Override
    public ImportOpenApiResponse importOpenApi(String projectId, String lineId, String idempotencyKey,
            byte[] document, String principalName, boolean allowLossy) {
        return importOpenApi(projectId, lineId, idempotencyKey, document, principalName, allowLossy, null, null);
    }

    @Override
    public ImportOpenApiResponse importOpenApi(String projectId, String lineId, String idempotencyKey,
            byte[] document, String principalName, boolean allowLossy, Long expectedRev, String planToken) {
        requireDocumentWithinLimits(document);
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId line = parseObjectId(lineId, FIELD_LINE_ID);
        UUID key = parseIdempotencyKey(idempotencyKey);
        // docs/04 §2：提交主体按登录名解析为 identity 表中的真实用户 ID
        ObjectId actorId = userDirectory().requireByUsername(principalName).userId();
        // docs/04 §2.2：写请求提交前重新授权 contract.write。守卫缺席（无 DB 测试上下文）时跳过 RBAC
        ProjectAccessGuard accessGuard = accessGuardProvider.getIfAvailable();
        if (accessGuard != null) {
            accessGuard.checkContractWrite(project, actorId);
        }

        OpenApiImport parsed = decodeDocument(document);
        // 语义摘要取原始文档字节：同键 + 同文档 → 重放，同键 + 异文档 → 冲突
        Sha256Digest inputHash = Sha256Digest.of(document);
        RevisionStore store = revisionStoreProvider.getObject();

        Optional<ReplayedChange> replayed = store.findByIdemKey(project, line, actorId, key);
        if (replayed.isPresent()) {
            ReplayedChange previous = replayed.get();
            if (!previous.inputHash().equals(inputHash)) {
                throw new RevisionConflict(RevisionConflict.Reason.IDEM_KEY_CONFLICT, null, -1);
            }
            Sha256Digest submittedRoot = previous.rootHash() != null
                    ? previous.rootHash()
                    : store.head(project, line).map(LineHead::rootHash).orElseGet(ObjectDigest::emptyRoot);
            return respond(previous.rev(), submittedRoot, true, true, parsed);
        }

        int blocked = blockedLosses(parsed);
        if (blocked > 0) {
            SpecFerryMetrics.recordImportLossesBlocked(blocked);
        }
        if (blocked > 0 && !allowLossy) {
            throw blockedLossException(parsed);
        }

        LineHead base = importBase(store, project, line);
        long baseRev = base.rev();
        String baseRootHash = base.rootHash().toHex();
        if (expectedRev != null && expectedRev != baseRev) {
            throw new RevisionConflict(RevisionConflict.Reason.EXPECTED_REV_MISMATCH, null, baseRev);
        }
        Map<ObjectId, StoredObject> existing = snapshot(store, project, line, baseRev);
        MergePlan plan = buildPlan(existing, parsed);
        if (!plan.conflicts().isEmpty()) {
            throw new ChangeValidationException(FIELD_CONFLICTS, conflictMessage(plan.conflicts()));
        }
        // P1-01：最终对象集业务校验（父子/成环/单例/HTTP 必填字段）
        ObjectSetValidator.validate(existing, plan.ops());
        // 导入产生 manual/examples/tests 变化时，复用与普通变更相同的字段权限判断
        ChangeServiceImpl.authorizeFieldWrites(plan.ops(), existing, project, actorId, accessGuard);

        if (planToken != null && !planToken.equals(computePlanToken(baseRev, baseRootHash, inputHash, plan))) {
            throw new RevisionConflict(RevisionConflict.Reason.EXPECTED_REV_MISMATCH, null, baseRev);
        }
        ChangeResult result = store.apply(
                new ChangeCommand(project, line, actorId, key, baseRev, inputHash, plan.ops()));
        boolean noop = plan.ops().isEmpty() || result.replay();
        if (!result.replay() && !plan.ops().isEmpty()) {
            SpecFerryMetrics.recordRevisionCommitted();
        }
        return respond(result.rev(), result.rootHash(), result.replay(), noop, parsed);
    }

    @Override
    public ImportOpenApiResponse.Preview previewOpenApi(String projectId, String lineId, byte[] document,
            String principalName) {
        requireDocumentWithinLimits(document);
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId line = parseObjectId(lineId, FIELD_LINE_ID);
        ObjectId actorId = userDirectory().requireByUsername(principalName).userId();
        ProjectAccessGuard accessGuard = accessGuardProvider.getIfAvailable();
        if (accessGuard != null) {
            accessGuard.checkContractWrite(project, actorId);
        }
        OpenApiImport parsed = decodeDocument(document);
        RevisionStore store = revisionStoreProvider.getObject();
        LineHead base = importBase(store, project, line);
        long baseRev = base.rev();
        String baseRootHash = base.rootHash().toHex();
        Map<ObjectId, StoredObject> existing = snapshot(store, project, line, baseRev);
        MergePlan plan = buildPlan(existing, parsed);
        List<ImportOpenApiResponse.PreviewConflict> conflicts = new ArrayList<>(plan.conflicts());
        try {
            ObjectSetValidator.validate(existing, plan.ops());
        } catch (ChangeValidationException e) {
            conflicts.add(new ImportOpenApiResponse.PreviewConflict(null, REASON_VALIDATION_FAILED,
                    e.getMessage() + " [" + e.field() + "]"));
        }
        int blocked = blockedLosses(parsed);
        String warning = blocked == 0 ? null : String.format(WARNING_PREVIEW_BLOCKED, blocked);
        List<LossView> losses = parsed.losses().stream().map(LossView::of).toList();
        Sha256Digest documentHash = Sha256Digest.of(document);
        String planToken = computePlanToken(baseRev, baseRootHash, documentHash, plan);
        return new ImportOpenApiResponse.Preview(baseRev, baseRootHash, plan.changes(), conflicts, losses,
                warning, planToken);
    }

    private static LineHead importBase(RevisionStore store, ObjectId project, ObjectId line) {
        return store.head(project, line).orElseGet(() -> new LineHead(0, ObjectDigest.emptyRoot()));
    }

    private static Map<ObjectId, StoredObject> snapshot(RevisionStore store, ObjectId project,
            ObjectId line, long rev) {
        Map<ObjectId, StoredObject> objects = new java.util.LinkedHashMap<>();
        store.loadAtRevision(project, line, rev).forEach(object -> objects.put(object.id(), object));
        return objects;
    }

    /**
     * 预览计划令牌：绑定基准 rev/根摘要、原始文档摘要与合并计划（changes/conflicts），
     * 任一项变化都会导致令牌不匹配，要求客户端重新预览。
     */
    private static String computePlanToken(long baseRev, String baseRootHash, Sha256Digest documentHash,
            MergePlan plan) {
        // 归属策略升级后，旧客户端缓存的预览必须重新核对。
        StringBuilder canonical = new StringBuilder("import-plan-v2\n")
                .append(baseRev).append('\n')
                .append(baseRootHash).append('\n')
                .append(documentHash.toHex()).append('\n');
        // 新对象每次解析都会生成新的候选 UUID，因此令牌只能绑定稳定身份（kind + identity），
        // 不能绑定候选 objectId，否则 preview 与 apply 两次解析永远不匹配。
        List<String> changeLines = plan.changes().stream()
                .map(change -> change.action() + "|" + change.kind() + "|" + change.identity() + "|"
                        + change.fieldChanges().stream().map(f -> f.reason() + ":" + f.path())
                                .sorted().collect(Collectors.joining("|")))
                .sorted()
                .toList();
        for (String line : changeLines) {
            canonical.append(line).append('\n');
        }
        List<String> conflictLines = plan.conflicts().stream()
                .map(conflict -> conflict.reason() + "|" + conflict.message())
                .sorted()
                .toList();
        for (String line : conflictLines) {
            canonical.append("conflict|").append(line).append('\n');
        }
        return Sha256Digest.of(canonical.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).toHex();
    }

    @Override
    public OpenApiExportFile exportOpenApi(String projectId, String lineId, String format, String principalName) {
        return exportOpenApi(projectId, lineId, format, principalName, null);
    }

    @Override
    public OpenApiExportPreview previewExport(String projectId, String lineId, String principalName,
            OpenApiExportPreview.Selection selection) {
        ExportSnapshot snapshot = prepareExport(projectId, lineId, principalName, selection);
        return OpenApiExportPreview.of(snapshot.rev(), snapshot.result());
    }

    private record ExportSnapshot(long rev, OpenApiExport result) {}

    private ExportSnapshot prepareExport(String projectId, String lineId, String principalName,
            OpenApiExportPreview.Selection selection) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId line = parseObjectId(lineId, FIELD_LINE_ID);
        ObjectId actorId = userDirectory().requireByUsername(principalName).userId();
        // docs/04 §2.2：导出按 contract.read 授权
        ProjectAccessGuard accessGuard = accessGuardProvider.getIfAvailable();
        if (accessGuard != null) {
            accessGuard.checkLineRead(project, line, actorId);
        }

        RevisionStore store = revisionStoreProvider.getObject();
        long rev = store.head(project, line).orElseThrow(() -> new LineNotFoundException(project, line)).rev();
        if (selection != null) {
            if (selection.expectedRev() == null || selection.keep() == null) {
                throw new ChangeValidationException(FIELD_DOCUMENT, "请提供检查过的版本和保留对象列表");
            }
            if (selection.expectedRev() != rev) {
                throw new RevisionConflict(RevisionConflict.Reason.EXPECTED_REV_MISMATCH, null, rev);
            }
        }
        List<IrObject> objects = store.loadAtRevision(project, line, rev).stream()
                .map(ImportExportServiceImpl::toIrObject)
                .toList();
        try {
            return new ExportSnapshot(rev, OpenApiExporter.encode(
                    objects, selection == null ? List.of() : selection.keep()));
        } catch (IllegalArgumentException e) {
            // 导出前置条件不满足（如 settings 重复、folder/schema 重名）：统一 422
            throw new ChangeValidationException(FIELD_DOCUMENT, e.getMessage());
        }
    }

    @Override
    public OpenApiExportFile exportOpenApi(String projectId, String lineId, String format, String principalName,
            OpenApiExportPreview.Selection selection) {
        OpenApiExport export = prepareExport(projectId, lineId, principalName, selection).result();
        for (ImportLoss loss : export.losses()) {
            if (ImportLoss.SEVERITY_BLOCKED.equals(loss.severity())) {
                throw new ChangeValidationException(FIELD_LOSSES, loss.fallback());
            }
        }
        String normalizedFormat = format == null ? "" : format.toLowerCase(Locale.ROOT);
        int warnings = export.losses().size();
        return switch (normalizedFormat) {
            case FORMAT_JSON -> new OpenApiExportFile(OpenApiCodec.toJsonString(export.document()),
                    CONTENT_TYPE_JSON, EXPORT_FILENAME_JSON, warnings);
            case FORMAT_YAML -> new OpenApiExportFile(toYaml(export.document()),
                    CONTENT_TYPE_YAML, EXPORT_FILENAME_YAML, warnings);
            default -> throw new ChangeValidationException(FIELD_FORMAT, "format 只接受 json 或 yaml");
        };
    }

    /** probe + decode + 空文档校验；导入与预览共用。 */
    private OpenApiImport decodeDocument(byte[] document) {
        // probe 永不抛出，先给出稳定提示；结构性错误由 decode 给出带指针的权威异常
        OpenApiCodec.ProbeResult probe = OpenApiCodec.probe(document);
        if (!probe.isDecodable()) {
            throw new OpenApiParseException(probe.detail());
        }
        OpenApiImport parsed = OpenApiCodec.decode(document);
        // decode 至少产出 settings 单例；无任何可读内容（paths:{} 且无 schemas）视为空文档拒绝
        if (parsed.folderCount() + parsed.operationCount() + parsed.schemaCount() == 0) {
            throw new ChangeValidationException(FIELD_DOCUMENT, "文档不含可导入的对象（需要至少一个 operation 或 schema）");
        }
        requireParsedWithinLimits(parsed);
        return parsed;
    }

    /** P1-07：导入/预览入口的文档字节限额（空文档与超限均在解析前拒绝）。 */
    private void requireDocumentWithinLimits(byte[] document) {
        if (document == null || document.length == 0) {
            throw new ChangeValidationException(FIELD_DOCUMENT, "文档不能为空");
        }
        if (document.length > limits.maxImportBytes()) {
            throw new ChangeValidationException(FIELD_DOCUMENT,
                    "文档大小 " + document.length + " 字节超过导入上限 " + limits.maxImportBytes() + " 字节");
        }
    }

    /** P1-07：解析结果的对象总数与单对象序列化大小限额（嵌套深度由 codec 解析器自身约束）。 */
    private void requireParsedWithinLimits(OpenApiImport parsed) {
        int total = parsed.objects().size();
        if (total > limits.maxSnapshotObjects()) {
            throw new ChangeValidationException(FIELD_DOCUMENT,
                    "解析出的对象总数 " + total + " 超过上限 " + limits.maxSnapshotObjects());
        }
        for (IrObject object : parsed.objects()) {
            long bytes = serializedSize(object.payload());
            if (bytes > limits.maxObjectBytes()) {
                throw new ChangeValidationException(FIELD_DOCUMENT,
                        "对象 " + object.id().value() + " 序列化后大小 " + bytes + " 字节超过单对象上限 "
                                + limits.maxObjectBytes() + " 字节");
            }
        }
    }

    private static long serializedSize(JsonNode node) {
        try {
            return JSON_MAPPER.writeValueAsBytes(node).length;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("对象序列化失败", e);
        }
    }

    /** 存储读模型还原为 IR 对象：payload 已剥离外层五键，IrObject.of 负责外层约束。 */
    private static IrObject toIrObject(StoredObject stored) {
        return IrObject.of(stored.kind(), stored.id(), stored.parentId(), stored.orderKey(), stored.payload());
    }

    // ------------------------------------------------------------------
    // 稳定身份合并计划（导入与预览共用）
    // ------------------------------------------------------------------

    /**
     * 新对象使用重映射后的目录。已有对象按字段归属合并，仅对最终值有变化的对象生成 Upsert。
     */
    private static MergePlan buildPlan(Map<ObjectId, StoredObject> existing, OpenApiImport parsed) {
        ExistingIndex index = indexExisting(existing);
        List<ImportOpenApiResponse.PreviewConflict> conflicts = new ArrayList<>();
        Map<ObjectId, ObjectId> idMap = new HashMap<>();
        Map<ObjectId, StoredObject> matched = new HashMap<>();
        Map<ObjectId, ObjectId> targetOwners = new HashMap<>();

        for (IrObject candidate : parsed.objects()) {
            StoredObject existingMatch = matchExisting(candidate, index, conflicts);
            ObjectId targetId = existingMatch != null ? existingMatch.id() : candidate.id();
            if (existingMatch != null) {
                ObjectId previousOwner = targetOwners.get(targetId);
                if (previousOwner != null) {
                    conflicts.add(new ImportOpenApiResponse.PreviewConflict(candidate.id().value(),
                            REASON_TARGET_COLLISION,
                            "候选对象 " + candidate.id().value() + " 与 " + previousOwner.value()
                                    + " 匹配到同一既有对象 " + targetId.value()));
                    targetId = candidate.id();
                    existingMatch = null;
                }
            }
            targetOwners.put(targetId, candidate.id());
            idMap.put(candidate.id(), targetId);
            if (existingMatch != null) {
                matched.put(candidate.id(), existingMatch);
            }
        }

        List<ChangeOp> ops = new ArrayList<>();
        List<ImportOpenApiResponse.PreviewChange> changes = new ArrayList<>();
        for (IrObject candidate : parsed.objects()) {
            ObjectId targetId = idMap.get(candidate.id());
            ObjectId parentId = candidate.parentId() == null
                    ? null
                    : idMap.getOrDefault(candidate.parentId(), candidate.parentId());
            StoredObject existingMatch = matched.get(candidate.id());
            List<ImportOpenApiResponse.FieldChange> fields = new ArrayList<>();
            IrObject finalObject = existingMatch == null
                    ? IrObject.of(candidate.kind(), targetId, parentId, candidate.orderKey(), candidate.payload())
                    : OpenApiMergePolicy.merge(existingMatch, candidate, parentId, fields);
            if (existingMatch != null && candidate.kind() == ObjectKind.SETTINGS) {
                OpenApiMergePolicy.checkAuthReferences(existing.values(), existingMatch, finalObject, conflicts);
            }
            String action = existingMatch == null ? ACTION_ADD
                    : sameObject(existingMatch, finalObject) ? ACTION_KEEP : ACTION_UPDATE;
            if (!ACTION_KEEP.equals(action)) {
                ops.add(new ChangeOp.Upsert(finalObject, null));
            }
            changes.add(new ImportOpenApiResponse.PreviewChange(action, targetId.value(),
                    finalObject.kind().code(), identityOf(candidate), fields));
        }
        return new MergePlan(ops, changes, conflicts, existing);
    }

    /** 为既有活动对象建立稳定身份索引（列表按 orderKey/id 排序保证选择确定性）。 */
    private static ExistingIndex indexExisting(Map<ObjectId, StoredObject> existing) {
        ExistingIndex index = new ExistingIndex();
        for (StoredObject object : existing.values()) {
            switch (object.kind()) {
                case SETTINGS -> index.settings.add(object);
                case FOLDER -> addToIndex(index.foldersByName, textField(object.payload(), "name"), object);
                case SCHEMA -> addToIndex(index.schemasByName, textField(object.payload(), "name"), object);
                case OPERATION -> {
                    String provenance = provenanceKey(object.payload());
                    if (provenance != null) {
                        addToIndex(index.operationsByProvenance, provenance, object);
                    }
                    String methodPath = methodPathKey(object.payload());
                    if (methodPath != null) {
                        addToIndex(index.operationsByMethodPath, methodPath, object);
                    }
                }
                default -> {
                    // 其它 kind 不参与 OpenAPI 身份匹配
                }
            }
        }
        sortIndexLists(index);
        return index;
    }

    private static void addToIndex(Map<String, List<StoredObject>> index, String key, StoredObject object) {
        if (key == null) {
            return;
        }
        index.computeIfAbsent(key, ignored -> new ArrayList<>()).add(object);
    }

    private static void sortIndexLists(ExistingIndex index) {
        Comparator<StoredObject> order = Comparator.comparing(StoredObject::orderKey)
                .thenComparing(object -> object.id().value());
        index.settings.sort(order);
        index.foldersByName.values().forEach(list -> list.sort(order));
        index.operationsByProvenance.values().forEach(list -> list.sort(order));
        index.operationsByMethodPath.values().forEach(list -> list.sort(order));
        index.schemasByName.values().forEach(list -> list.sort(order));
    }

    /** 按稳定身份匹配既有对象：settings 单例、folder/schema 按 name、operation 先 provenance.key 再 method+path。 */
    private static StoredObject matchExisting(IrObject candidate, ExistingIndex index,
            List<ImportOpenApiResponse.PreviewConflict> conflicts) {
        return switch (candidate.kind()) {
            case SETTINGS -> pickUnique(index.settings, candidate, conflicts,
                    REASON_AMBIGUOUS_SETTINGS, "settings 对象");
            case FOLDER -> pickUnique(index.foldersByName.get(textField(candidate.payload(), "name")),
                    candidate, conflicts, REASON_AMBIGUOUS_FOLDER, "folder(name)");
            case SCHEMA -> pickUnique(index.schemasByName.get(textField(candidate.payload(), "name")),
                    candidate, conflicts, REASON_AMBIGUOUS_SCHEMA, "schema(name)");
            case OPERATION -> {
                String provenance = provenanceKey(candidate.payload());
                List<StoredObject> byProvenance = provenance == null
                        ? null
                        : index.operationsByProvenance.get(provenance);
                if (byProvenance != null && !byProvenance.isEmpty()) {
                    yield pickUnique(byProvenance, candidate, conflicts,
                            REASON_AMBIGUOUS_OPERATION, "operation(provenance.key)");
                }
                String methodPath = methodPathKey(candidate.payload());
                List<StoredObject> byMethodPath = methodPath == null
                        ? null
                        : index.operationsByMethodPath.get(methodPath);
                yield pickUnique(byMethodPath, candidate, conflicts,
                        REASON_AMBIGUOUS_OPERATION, "operation(method+path)");
            }
            default -> null;
        };
    }

    private static StoredObject pickUnique(List<StoredObject> matches, IrObject candidate,
            List<ImportOpenApiResponse.PreviewConflict> conflicts, String reason, String label) {
        if (matches == null || matches.isEmpty()) {
            return null;
        }
        if (matches.size() > 1) {
            String ids = matches.stream().map(object -> object.id().value()).collect(Collectors.joining(", "));
            conflicts.add(new ImportOpenApiResponse.PreviewConflict(candidate.id().value(), reason,
                    "候选对象 " + candidate.id().value() + " 匹配到多个既有 " + label + ": " + ids
                            + "，无法确定合并目标"));
        }
        return matches.get(0);
    }

    /** 最终对象与既有对象是否完全一致（kind/parentId/orderKey/payload 全部相等）。 */
    private static boolean sameObject(StoredObject existing, IrObject finalObject) {
        return existing.kind() == finalObject.kind()
                && Objects.equals(existing.parentId(), finalObject.parentId())
                && existing.orderKey().equals(finalObject.orderKey())
                && existing.payload().equals(finalObject.payload());
    }

    private static String identityOf(IrObject object) {
        return switch (object.kind()) {
            case SETTINGS -> "settings";
            case FOLDER -> "name=" + textField(object.payload(), "name");
            case SCHEMA -> "name=" + textField(object.payload(), "name");
            case OPERATION -> {
                String provenance = provenanceKey(object.payload());
                String methodPath = methodPathKey(object.payload());
                yield "key=" + (provenance != null ? provenance : methodPath);
            }
            default -> object.id().value();
        };
    }

    private static String textField(ObjectNode payload, String field) {
        JsonNode value = payload.get(field);
        if (value == null || !value.isTextual() || value.textValue().isBlank()) {
            return null;
        }
        return value.textValue();
    }

    private static String provenanceKey(ObjectNode payload) {
        JsonNode provenance = payload.get("provenance");
        if (provenance == null || !provenance.isObject()) {
            return null;
        }
        JsonNode key = provenance.get("key");
        if (key == null || !key.isTextual() || key.textValue().isBlank()) {
            return null;
        }
        return key.textValue().trim();
    }

    /** method+path 归一化键：method 去空白转大写，path 原样。 */
    private static String methodPathKey(ObjectNode payload) {
        JsonNode contract = payload.get("contract");
        if (contract == null || !contract.isObject()) {
            return null;
        }
        JsonNode method = contract.get("method");
        JsonNode path = contract.get("path");
        if (method == null || !method.isTextual() || method.textValue().isBlank()
                || path == null || !path.isTextual() || path.textValue().isBlank()) {
            return null;
        }
        return method.textValue().trim().toUpperCase(Locale.ROOT) + " " + path.textValue();
    }

    // ------------------------------------------------------------------
    // 响应与错误
    // ------------------------------------------------------------------

    /** 组装导入响应；存在 blocked 级损失时附 warning 提示。 */
    private static ImportOpenApiResponse respond(long rev, Sha256Digest rootHash, boolean replay, boolean noop,
            OpenApiImport parsed) {
        int blocked = blockedLosses(parsed);
        String warning = blockedWarning(blocked, replay);
        return new ImportOpenApiResponse(rev, rootHash.toHex(), replay,
                new ImportOpenApiResponse.Counts(parsed.operationCount(), parsed.schemaCount(),
                        parsed.folderCount(), parsed.hasSettings()),
                parsed.losses().stream().map(LossView::of).toList(),
                warning, noop);
    }

    private static String blockedWarning(int blocked, boolean replay) {
        if (blocked == 0) {
            return null;
        }
        return String.format(replay ? WARNING_BLOCKED_REPLAY : WARNING_BLOCKED_LOSSES, blocked);
    }

    private static ChangeValidationException blockedLossException(OpenApiImport parsed) {
        List<ImportLoss> blocked = parsed.losses().stream()
                .filter(loss -> ImportLoss.SEVERITY_BLOCKED.equals(loss.severity()))
                .toList();
        String details = blocked.stream()
                .map(loss -> (loss.objectId() == null ? "" : "objectId=" + loss.objectId() + " ")
                        + "pointer=" + (loss.pointer() == null ? "" : loss.pointer())
                        + " reason=" + loss.reason()
                        + (loss.fallback() == null || loss.fallback().isBlank() ? "" : " fallback=" + loss.fallback()))
                .collect(Collectors.joining("; "));
        return new ChangeValidationException(FIELD_LOSSES,
                "文档包含 " + blocked.size() + " 条阻断级损失（severity=blocked），默认拒绝导入；"
                        + "如需强制导入请设置 allowLossy=true。损失明细: " + details);
    }

    private static String conflictMessage(List<ImportOpenApiResponse.PreviewConflict> conflicts) {
        return "导入合并存在冲突，拒绝写入: " + conflicts.stream()
                .map(conflict -> conflict.message()
                        + (conflict.reason() == null ? "" : " [" + conflict.reason() + "]"))
                .collect(Collectors.joining("; "));
    }

    private static int blockedLosses(OpenApiImport parsed) {
        return (int) parsed.losses().stream()
                .filter(loss -> ImportLoss.SEVERITY_BLOCKED.equals(loss.severity()))
                .count();
    }

    /** YAML 用默认写法输出（P0 只保 JSON 的确定性，yaml 失败属环境异常）。 */
    private String toYaml(JsonNode document) {
        try {
            return yamlMapper.writeValueAsString(document);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("OpenAPI 文档 YAML 序列化失败", e);
        }
    }

    /** 身份目录与 RevisionStore 同条件装配（均依赖 JdbcTemplate），缺席即装配错误。 */
    private UserDirectory userDirectory() {
        UserDirectory directory = userDirectoryProvider.getIfAvailable();
        if (directory == null) {
            throw new IllegalStateException("UserDirectory 未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        return directory;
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

    /** 既有对象稳定身份索引。 */
    private static final class ExistingIndex {
        private final List<StoredObject> settings = new ArrayList<>();
        private final Map<String, List<StoredObject>> foldersByName = new HashMap<>();
        private final Map<String, List<StoredObject>> operationsByProvenance = new HashMap<>();
        private final Map<String, List<StoredObject>> operationsByMethodPath = new HashMap<>();
        private final Map<String, List<StoredObject>> schemasByName = new HashMap<>();
    }

    /** 合并计划：待提交操作、预览变更、冲突与既有对象索引。 */
    private record MergePlan(
            List<ChangeOp> ops,
            List<ImportOpenApiResponse.PreviewChange> changes,
            List<ImportOpenApiResponse.PreviewConflict> conflicts,
            Map<ObjectId, StoredObject> existing) {
    }
}
