package io.specferry.apps.server.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.apps.server.api.dto.ChangeItemDto;
import io.specferry.apps.server.api.dto.ChangeRequestDto;
import io.specferry.apps.server.api.dto.ChangeResponse;
import io.specferry.apps.server.api.dto.DuplicateSettingsConflict;
import io.specferry.apps.server.api.dto.LineDiagnosticsResponse;
import io.specferry.apps.server.api.dto.RepairDuplicateSettingsRequestDto;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.service.ChangeService;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.LineDiagnosticsService;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.revision.LineHead;
import io.specferry.core.model.revision.LineNotFoundException;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.model.revision.StoredObject;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 协作线诊断与重复 SETTINGS 清理实现（09-B01/10-B01）。
 *
 * <p>诊断路径：解析主体 → 校验项目/协作线存在 → {@code contract.read} 授权 → 读取活动对象，
 * 只读不写库。重复 SETTINGS 通过 {@link RevisionStore#loadByKind} 获取；结构异常通过
 * {@link RevisionStore#loadAll} 检查，现有非法数据以 conflicts 返回而不抛异常。
 * {@code object_head.rev} 与项目存在性经 {@link ObjectProvider} 延迟解析的 {@link JdbcTemplate}
 * 查询，缺席（无 DB 测试上下文）时降级为 rev=null / 跳过项目存在性检查。
 *
 * <p>修复路径：先按当前活动 SETTINGS 构造删除除保留项外的全部 SETTINGS 的
 * {@link ChangeRequestDto}，再委托 {@link ChangeService#submit} 完成写权限、字段权限、
 * 幂等、水位校验、审计与 outbox，不重复实现唯一写入口。
 */
@Service
public class LineDiagnosticsServiceImpl implements LineDiagnosticsService {

    private static final String FIELD_PROJECT_ID = "projectId";
    private static final String FIELD_LINE_ID = "lineId";
    private static final String FIELD_KEEP_OBJECT_ID = "keepObjectId";
    private static final String FIELD_EXPECTED_REV = "expectedRev";
    private static final String FIELD_IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final String FIELD_SETTINGS = "settings";

    private static final String MESSAGE_NOT_UUID = "必须是规范形式的 UUID v4";

    private static final String SELECT_PROJECT_ID = "SELECT id FROM project WHERE id = ?";

    private static final String SELECT_OBJECT_HEAD_REV =
            "SELECT rev FROM object_head WHERE project_id = ? AND line_id = ? AND object_id = ?";

    private static final String TYPE_OPERATION_MISSING_METHOD = "OPERATION_MISSING_METHOD";
    private static final String TYPE_OPERATION_MISSING_PATH = "OPERATION_MISSING_PATH";
    private static final String TYPE_PARENT_NOT_FOUND = "PARENT_NOT_FOUND";
    private static final String TYPE_PARENT_NOT_FOLDER = "PARENT_NOT_FOLDER";
    private static final String TYPE_PARENT_CYCLE = "PARENT_CYCLE";

    private final ObjectProvider<RevisionStore> revisionStoreProvider;
    private final ObjectProvider<UserDirectory> userDirectoryProvider;
    private final ObjectProvider<ProjectAccessGuard> accessGuardProvider;
    private final ObjectProvider<JdbcTemplate> jdbcTemplateProvider;
    private final ChangeService changeService;

    @Autowired
    public LineDiagnosticsServiceImpl(ObjectProvider<RevisionStore> revisionStoreProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider,
            ObjectProvider<JdbcTemplate> jdbcTemplateProvider,
            ChangeService changeService) {
        this.revisionStoreProvider = revisionStoreProvider;
        this.userDirectoryProvider = userDirectoryProvider;
        this.accessGuardProvider = accessGuardProvider;
        this.jdbcTemplateProvider = jdbcTemplateProvider;
        this.changeService = changeService;
    }

    @Override
    public LineDiagnosticsResponse diagnose(String projectId, String lineId, String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId line = parseObjectId(lineId, FIELD_LINE_ID);
        ObjectId actorId = requireActor(principalName);
        // 项目不存在返回明确 422（避免直接落入 guard 的统一 403）；存在性检查不替代授权
        requireProjectExists(project);
        authorizeContractRead(project, actorId);

        RevisionStore store = revisionStore();
        LineHead head = store.head(project, line)
                .orElseThrow(() -> new LineNotFoundException(project, line));

        List<DuplicateSettingsConflict> conflicts = new ArrayList<>();
        List<StoredObject> settings = safeList(store.loadByKind(project, line, ObjectKind.SETTINGS));
        if (settings.size() > 1) {
            conflicts.add(buildDuplicateSettingsConflict(project, line, settings));
        }
        // 结构检查独立于重复 SETTINGS：已有非法数据只作为 conflicts 报告，不抛异常
        List<StoredObject> all = safeList(store.loadAll(project, line));
        conflicts.addAll(structuralConflicts(all));

        boolean hasDuplicateSettings = conflicts.stream()
                .anyMatch(conflict -> DuplicateSettingsConflict.TYPE_DUPLICATE_SETTINGS.equals(conflict.type()));
        String repairEndpoint = hasDuplicateSettings ? repairEndpoint(project, line) : null;
        String repairHint = hasDuplicateSettings
                ? "确认要保留的 SETTINGS 后，携带 Idempotency-Key 与请求体 {keepObjectId, expectedRev} 调用修复端点，"
                        + "将删除其余重复 SETTINGS 并产生新 revision"
                : null;
        return new LineDiagnosticsResponse(project.value(), line.value(), head.rev(), head.rootHash().toHex(),
                conflicts.isEmpty(), conflicts, repairEndpoint, repairHint);
    }

    @Override
    public ChangeResponse repairDuplicateSettings(String projectId, String lineId, String idempotencyKey,
            RepairDuplicateSettingsRequestDto request, String principalName) {
        if (request == null) {
            throw new ChangeValidationException("request", "请求体不能为空");
        }
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId line = parseObjectId(lineId, FIELD_LINE_ID);
        ObjectId keepId = parseObjectId(request.keepObjectId(), FIELD_KEEP_OBJECT_ID);
        Long expectedRev = request.expectedRev();
        if (expectedRev == null) {
            throw new ChangeValidationException(FIELD_EXPECTED_REV, "expectedRev 不能为空");
        }
        if (expectedRev < 0) {
            throw new ChangeValidationException(FIELD_EXPECTED_REV, "expectedRev 不能为负数");
        }
        parseIdempotencyKey(idempotencyKey);
        requireProjectExists(project);

        RevisionStore store = revisionStore();
        store.head(project, line).orElseThrow(() -> new LineNotFoundException(project, line));
        List<StoredObject> settings = safeList(store.loadByKind(project, line, ObjectKind.SETTINGS));
        if (settings.size() <= 1) {
            throw new ChangeValidationException(FIELD_SETTINGS,
                    "当前活动 SETTINGS 数量为 " + settings.size() + "，没有需要清理的重复对象");
        }
        boolean keepActive = settings.stream().anyMatch(object -> object.id().equals(keepId));
        if (!keepActive) {
            throw new ChangeValidationException(FIELD_KEEP_OBJECT_ID,
                    "keepObjectId 不在当前活动 SETTINGS 中: " + keepId.value());
        }
        List<ChangeItemDto> changes = settings.stream()
                .filter(object -> !object.id().equals(keepId))
                .map(object -> new ChangeItemDto(ChangeItemDto.OP_DELETE, null, object.id().value(), null))
                .toList();
        ChangeRequestDto changeRequest = new ChangeRequestDto(expectedRev, changes);
        // 写权限（contract.write）、manual/test 字段权限、幂等重放、expectedRev 水位冲突与审计
        // 全部由 ChangeService 统一处理，这里不重复实现唯一写入口
        return changeService.submit(project.value(), line.value(), idempotencyKey, changeRequest, principalName);
    }

    /**
     * 构造重复 SETTINGS 冲突与建议保留项。
     *
     * <p>建议保留规则（确定性，避免同一快照多次诊断给出不同建议）：
     * <ol>
     *   <li>优先保留带非空人工说明（{@code payload.manual} 非空）的候选，避免清理时丢失人工内容；</li>
     *   <li>同类候选中保留 {@code object_head.rev} 最大者（最近被修改），rev 缺失按最小值处理；</li>
     *   <li>仍并列时保留 objectId 字典序最小者。</li>
     * </ol>
     */
    private DuplicateSettingsConflict buildDuplicateSettingsConflict(ObjectId project, ObjectId line,
            List<StoredObject> settings) {
        List<CandidateInfo> infos = new ArrayList<>(settings.size());
        for (StoredObject object : settings) {
            infos.add(new CandidateInfo(
                    object.id(),
                    findObjectHeadRev(project, line, object.id()),
                    summarizeTitle(object.payload()),
                    hasManualContent(object.payload())));
        }
        Comparator<CandidateInfo> preference = Comparator
                .comparingInt((CandidateInfo info) -> info.hasManualContent() ? 0 : 1)
                .thenComparing((CandidateInfo info) -> info.rev() == null ? Long.MIN_VALUE : info.rev(),
                        Comparator.<Long>reverseOrder())
                .thenComparing(info -> info.objectId().value());
        CandidateInfo recommended = infos.stream().min(preference).orElseThrow();
        List<DuplicateSettingsConflict.Candidate> candidates = infos.stream()
                .map(info -> new DuplicateSettingsConflict.Candidate(
                        info.objectId().value(), info.rev(), info.title(),
                        info.objectId().equals(recommended.objectId())))
                .toList();
        String message = "发现 " + settings.size() + " 个活动的 SETTINGS 对象（settings 应为单例），导出可能出现歧义；"
                + "建议保留 " + recommended.objectId().value();
        return DuplicateSettingsConflict.duplicateSettings(message, candidates);
    }

    /** 读取对象当前最后变更 rev；无 JdbcTemplate（测试上下文）或查不到时返回 null。 */
    private Long findObjectHeadRev(ObjectId project, ObjectId line, ObjectId objectId) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            return null;
        }
        List<Long> rows = jdbcTemplate.query(SELECT_OBJECT_HEAD_REV,
                (rs, rowNum) -> rs.getLong("rev"),
                project.toBytes(), line.toBytes(), objectId.toBytes());
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 标题摘要：优先 payload 的 title/name，其次 manual.summary/name/title。 */
    private static String summarizeTitle(ObjectNode payload) {
        if (payload == null) {
            return null;
        }
        for (String field : List.of("title", "name")) {
            JsonNode value = payload.get(field);
            if (value != null && value.isTextual() && !value.textValue().isBlank()) {
                return value.textValue();
            }
        }
        JsonNode manual = payload.get("manual");
        if (manual != null && manual.isObject()) {
            for (String field : List.of("summary", "name", "title")) {
                JsonNode value = manual.get(field);
                if (value != null && value.isTextual() && !value.textValue().isBlank()) {
                    return value.textValue();
                }
            }
        }
        return null;
    }

    /** 人工内容是否非空（与 ChangeServiceImpl 对 manual 字段组的判定口径一致）。 */
    private static boolean hasManualContent(ObjectNode payload) {
        if (payload == null) {
            return false;
        }
        JsonNode manual = payload.get("manual");
        if (manual == null || manual.isNull()) {
            return false;
        }
        if (manual.isTextual()) {
            return !manual.textValue().isBlank();
        }
        if (manual.isArray() || manual.isObject()) {
            return !manual.isEmpty();
        }
        return true;
    }

    /** 结构冲突只读检查：operation 必填字段、parentId 有效性、父子成环。 */
    private static List<DuplicateSettingsConflict> structuralConflicts(List<StoredObject> objects) {
        List<DuplicateSettingsConflict> conflicts = new ArrayList<>();
        Map<ObjectId, StoredObject> byId = new LinkedHashMap<>();
        for (StoredObject object : objects) {
            byId.put(object.id(), object);
        }
        for (StoredObject object : objects) {
            if (object.kind() == ObjectKind.OPERATION) {
                checkOperation(object, conflicts);
            }
            checkParent(object, byId, conflicts);
        }
        checkCycles(objects, byId, conflicts);
        return conflicts;
    }

    private static void checkOperation(StoredObject object, List<DuplicateSettingsConflict> conflicts) {
        JsonNode contract = object.payload().get("contract");
        JsonNode method = contract != null && contract.isObject() ? contract.get("method") : null;
        if (method == null || !method.isTextual() || method.textValue().isBlank()) {
            conflicts.add(DuplicateSettingsConflict.structural(TYPE_OPERATION_MISSING_METHOD,
                    "operation " + object.id().value() + " 缺少 contract.method 字段", object.id().value()));
        }
        JsonNode path = contract != null && contract.isObject() ? contract.get("path") : null;
        if (path == null || !path.isTextual() || !path.textValue().startsWith("/")) {
            conflicts.add(DuplicateSettingsConflict.structural(TYPE_OPERATION_MISSING_PATH,
                    "operation " + object.id().value() + " 的 contract.path 缺失或未以 / 开头",
                    object.id().value()));
        }
    }

    private static void checkParent(StoredObject object, Map<ObjectId, StoredObject> byId,
            List<DuplicateSettingsConflict> conflicts) {
        ObjectId parentId = object.parentId();
        if (parentId == null) {
            return;
        }
        StoredObject parent = byId.get(parentId);
        if (parent == null) {
            conflicts.add(DuplicateSettingsConflict.structural(TYPE_PARENT_NOT_FOUND,
                    "对象 " + object.id().value() + " 的 parentId 指向不存在的对象 " + parentId.value(),
                    object.id().value()));
        } else if (parent.kind() != ObjectKind.FOLDER) {
            conflicts.add(DuplicateSettingsConflict.structural(TYPE_PARENT_NOT_FOLDER,
                    "对象 " + object.id().value() + " 的 parentId 指向的对象 " + parentId.value()
                            + " 不是目录（kind=" + parent.kind().code() + "）",
                    object.id().value()));
        }
    }

    private static void checkCycles(List<StoredObject> objects, Map<ObjectId, StoredObject> byId,
            List<DuplicateSettingsConflict> conflicts) {
        Set<ObjectId> visited = new HashSet<>();
        for (StoredObject object : objects) {
            if (visited.contains(object.id())) {
                continue;
            }
            Set<ObjectId> path = new LinkedHashSet<>();
            StoredObject cursor = object;
            while (cursor != null) {
                if (!path.add(cursor.id())) {
                    conflicts.add(DuplicateSettingsConflict.structural(TYPE_PARENT_CYCLE,
                            "对象 " + cursor.id().value() + " 的父子关系成环", cursor.id().value()));
                    break;
                }
                if (visited.contains(cursor.id())) {
                    break;
                }
                ObjectId parentId = cursor.parentId();
                cursor = parentId == null ? null : byId.get(parentId);
            }
            visited.addAll(path);
        }
    }

    private static String repairEndpoint(ObjectId project, ObjectId line) {
        return "/api/v1/projects/" + project.value() + "/lines/" + line.value()
                + "/diagnostics/repair-duplicate-settings";
    }

    private ObjectId requireActor(String principalName) {
        UserDirectory directory = userDirectoryProvider.getIfAvailable();
        if (directory == null) {
            throw new IllegalStateException("UserDirectory 未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        return directory.requireByUsername(principalName).userId();
    }

    /** 项目存在性检查：仅在 JdbcTemplate 可用时查询；不存在返回 422（避免引入未映射异常）。 */
    private void requireProjectExists(ObjectId project) {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            return;
        }
        List<byte[]> rows = jdbcTemplate.query(SELECT_PROJECT_ID,
                (rs, rowNum) -> rs.getBytes("id"), project.toBytes());
        if (rows.isEmpty()) {
            throw new ChangeValidationException(FIELD_PROJECT_ID, "项目不存在: " + project.value());
        }
    }

    private void authorizeContractRead(ObjectId project, ObjectId actorId) {
        ProjectAccessGuard guard = accessGuardProvider.getIfAvailable();
        if (guard != null) {
            guard.checkContractRead(project, actorId);
        }
    }

    private RevisionStore revisionStore() {
        RevisionStore store = revisionStoreProvider.getIfAvailable();
        if (store == null) {
            throw new IllegalStateException("RevisionStore 未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        return store;
    }

    private static <T> List<T> safeList(List<T> list) {
        return list == null ? List.of() : list;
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

    private static void parseIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ChangeValidationException(FIELD_IDEMPOTENCY_KEY, "必须是 UUID");
        }
        try {
            UUID.fromString(idempotencyKey);
        } catch (IllegalArgumentException e) {
            throw new ChangeValidationException(FIELD_IDEMPOTENCY_KEY, "必须是合法的 UUID");
        }
    }

    /** 重复 SETTINGS 候选的中间视图（含推荐保留规则所需的字段）。 */
    private record CandidateInfo(ObjectId objectId, Long rev, String title, boolean hasManualContent) {
    }
}
