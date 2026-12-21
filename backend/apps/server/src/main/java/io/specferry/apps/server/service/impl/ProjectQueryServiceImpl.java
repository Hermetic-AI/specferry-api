package io.specferry.apps.server.service.impl;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.apps.server.api.dto.CapabilitiesResponse;
import io.specferry.apps.server.api.dto.LineView;
import io.specferry.apps.server.api.dto.ProjectView;
import io.specferry.apps.server.api.dto.SnapshotObject;
import io.specferry.apps.server.api.dto.SnapshotResponse;
import io.specferry.apps.server.api.dto.WorkspaceView;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.LineArchivedException;
import io.specferry.apps.server.service.ProjectArchivedException;
import io.specferry.apps.server.service.ProjectQueryService;
import io.specferry.apps.server.service.SnapshotTooLargeException;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.LineHead;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.model.revision.StoredObject;
import io.specferry.core.policy.Action;
import io.specferry.core.policy.PolicyProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 项目/协作线只读查询实现（P0 联调读接口 + P2-07 查询降本）。
 *
 * <p>P2-07：项目列表与能力清单不再逐项目/逐动作调用 {@link PolicyProvider}，改为批量 SQL 一次
 * 查出主体在该空间/项目可用的动作集合（口径与 {@code JdbcPolicyProvider} 等价：项目归属空间、
 * 主体为 ACTIVE 空间成员、role_binding 为 workspace 或 project 作用域、角色归属同空间、
 * role_action 命中且未过期）；项目列表用 SQL JOIN 直接过滤出持有 {@code contract.read} 的项目，
 * 避免 N+1。写路径仍由 {@code JdbcPolicyProvider} 做单次授权判定。
 *
 * <p>归档语义（P1-03/P2-07）：项目列表排除归档项目（{@code state='ACTIVE' AND archived_at IS NULL}）；
 * 按 ID 读取协作线/快照时若项目已归档返回 409 PROJECT_ARCHIVED，协作线已归档返回 409 LINE_ARCHIVED；
 * 协作线列表默认排除归档线（可传 includeArchived=true）。
 *
 * <p>快照分页与限额：{@code offset/limit} 可空（不传返回全部，兼容旧客户端）；单次快照对象数超过
 * {@code specferry.limits.max-snapshot-objects}（默认 10000）返回 422 SNAPSHOT_TOO_LARGE。
 *
 * <p>各协作者经 {@link ObjectProvider} 延迟解析，缺席时报装配错误（与既有 service 实现一致）。
 */
@Service
public class ProjectQueryServiceImpl implements ProjectQueryService {

    private static final String FIELD_PROJECT_ID = "projectId";
    private static final String FIELD_LINE_ID = "lineId";
    private static final String FIELD_REV = "rev";
    private static final String FIELD_OFFSET = "offset";
    private static final String FIELD_LIMIT = "limit";
    private static final String MESSAGE_NOT_UUID = "必须是规范形式的 UUID v4";

    private static final String STATE_ACTIVE = "ACTIVE";
    private static final String STATE_ARCHIVED = "ARCHIVED";

    /** 默认单次快照对象上限（可经 specferry.limits.max-snapshot-objects 覆盖）。 */
    static final long DEFAULT_MAX_SNAPSHOT_OBJECTS = 10000L;

    /**
     * 可访问项目：一次 SQL 完成「项目归属空间 + ACTIVE 成员 + workspace/project 作用域绑定 +
     * 角色同空间 + role_action 命中 contract.read + 未过期 + 项目未归档」，避免逐项目判定。
     */
    private static final String SELECT_ACCESSIBLE_PROJECTS =
            "SELECT DISTINCT p.id, p.workspace_id, p.slug, COALESCE(p.display_name, p.slug) AS display_name"
                    + " FROM project p"
                    + " JOIN workspace_member wm ON wm.workspace_id = p.workspace_id"
                    + " AND wm.user_id = ? AND wm.state = 'ACTIVE'"
                    + " JOIN role_binding rb ON rb.workspace_id = p.workspace_id"
                    + " AND rb.subject_type = 'user' AND rb.subject_id = ?"
                    + " AND ((rb.scope_type = 'workspace' AND rb.scope_id = p.workspace_id)"
                    + " OR (rb.scope_type = 'project' AND rb.scope_id = p.id))"
                    + " AND (rb.expires_at IS NULL OR rb.expires_at > ?)"
                    + " JOIN role r ON r.id = rb.role_id AND r.workspace_id = rb.workspace_id"
                    + " JOIN role_action ra ON ra.role_id = rb.role_id AND ra.action = ?"
                    + " WHERE p.state = 'ACTIVE' AND p.archived_at IS NULL"
                    + " ORDER BY p.slug ASC";

    private static final String SELECT_PROJECT_WORKSPACE =
            "SELECT workspace_id FROM project WHERE id = ?";

    /**
     * 空间目录：当前主体为 ACTIVE 成员且空间本身 ACTIVE。
     * default 空间排最前，其余按加入时间，与创建项目时缺省空间的选择顺序一致。
     */
    private static final String SELECT_ACTIVE_WORKSPACES =
            "SELECT w.id, w.slug, COALESCE(w.display_name,w.slug) AS display_name, "
                    + WorkspaceRoles.MANAGE_ANY + " AS manager FROM workspace w"
                    + " JOIN workspace_member wm ON wm.workspace_id = w.id"
                    + " AND wm.user_id = ? AND wm.state = 'ACTIVE'"
                    + " WHERE w.state = 'ACTIVE'"
                    + " ORDER BY CASE WHEN w.slug = 'default' THEN 0 ELSE 1 END"
                    + ", wm.joined_at ASC, w.id ASC";

    /** 项目归档状态（用于读写提示）。 */
    private static final String SELECT_PROJECT_STATE =
            "SELECT state, archived_at FROM project WHERE id = ?";

    /** 协作线列表（默认排除归档线）。 */
    private static final String SELECT_LINES_ACTIVE =
            "SELECT line_id, name, head_rev, root_hash FROM project_line"
                    + " WHERE project_id = ? AND archived_at IS NULL ORDER BY name ASC, line_id ASC";

    private static final String SELECT_LINES_ALL =
            "SELECT line_id, name, head_rev, root_hash FROM project_line"
                    + " WHERE project_id = ? ORDER BY name ASC, line_id ASC";

    private static final String SELECT_LINE_ARCHIVED =
            "SELECT archived_at FROM project_line WHERE project_id = ? AND line_id = ?";

    private static final String SELECT_CHANGE_SET_ROOT =
            "SELECT root_hash FROM change_set WHERE project_id = ? AND line_id = ? AND rev = ?";

    /** 一次查出主体在项目/空间作用域下所有有效动作（capabilities 用）。 */
    private static final String SELECT_GRANTED_ACTIONS =
            "SELECT DISTINCT ra.action FROM role_binding rb"
                    + " JOIN role r ON r.id = rb.role_id AND r.workspace_id = rb.workspace_id"
                    + " JOIN role_action ra ON ra.role_id = rb.role_id"
                    + " JOIN workspace_member wm ON wm.workspace_id = rb.workspace_id"
                    + " AND wm.user_id = rb.subject_id AND wm.state = 'ACTIVE'"
                    + " WHERE rb.workspace_id = ? AND rb.subject_type = 'user' AND rb.subject_id = ?"
                    + " AND ((rb.scope_type = 'workspace' AND rb.scope_id = ?)"
                    + " OR (rb.scope_type = 'project' AND rb.scope_id = ?))"
                    + " AND (rb.expires_at IS NULL OR rb.expires_at > ?)";

    private final ObjectProvider<JdbcTemplate> jdbcTemplateProvider;
    private final ObjectProvider<UserDirectory> userDirectoryProvider;
    private final ObjectProvider<PolicyProvider> policyProviderProvider;
    private final ObjectProvider<ProjectAccessGuard> accessGuardProvider;
    private final ObjectProvider<RevisionStore> revisionStoreProvider;
    private final long maxSnapshotObjects;

    @Autowired
    public ProjectQueryServiceImpl(ObjectProvider<JdbcTemplate> jdbcTemplateProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<PolicyProvider> policyProviderProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider,
            ObjectProvider<RevisionStore> revisionStoreProvider,
            @Value("${specferry.limits.max-snapshot-objects:10000}") long maxSnapshotObjects) {
        this.jdbcTemplateProvider = jdbcTemplateProvider;
        this.userDirectoryProvider = userDirectoryProvider;
        this.policyProviderProvider = policyProviderProvider;
        this.accessGuardProvider = accessGuardProvider;
        this.revisionStoreProvider = revisionStoreProvider;
        this.maxSnapshotObjects = maxSnapshotObjects > 0 ? maxSnapshotObjects : DEFAULT_MAX_SNAPSHOT_OBJECTS;
    }

    /** 兼容旧构造（测试直接构造）：使用默认快照对象上限。 */
    public ProjectQueryServiceImpl(ObjectProvider<JdbcTemplate> jdbcTemplateProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<PolicyProvider> policyProviderProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider,
            ObjectProvider<RevisionStore> revisionStoreProvider) {
        this(jdbcTemplateProvider, userDirectoryProvider, policyProviderProvider, accessGuardProvider,
                revisionStoreProvider, DEFAULT_MAX_SNAPSHOT_OBJECTS);
    }

    @Override
    public List<ProjectView> listProjects(String principalName) {
        ObjectId actorId = requireActor(principalName);
        // P2-07：单条 SQL 过滤可访问项目（等价于逐项目 policy.decide(contract.read)），避免 N+1
        return jdbc().query(SELECT_ACCESSIBLE_PROJECTS, (rs, rowNum) -> new ProjectView(
                ObjectId.fromBytes(rs.getBytes("id")).value(),
                ObjectId.fromBytes(rs.getBytes("workspace_id")).value(),
                rs.getString("slug"),
                rs.getString("display_name")),
                actorId.toBytes(), actorId.toBytes(), LocalDateTime.now(ZoneOffset.UTC),
                Action.CONTRACT_READ.code());
    }

    @Override
    public List<WorkspaceView> listWorkspaces(String principalName) {
        ObjectId actorId = requireActor(principalName);
        return jdbc().query(SELECT_ACTIVE_WORKSPACES, (rs, rowNum) -> {
            String slug = rs.getString("slug");
            return new WorkspaceView(
                    ObjectId.fromBytes(rs.getBytes("id")).value(),
                    slug,
                    rs.getString("display_name"),
                    "default".equals(slug),
                    rs.getBoolean("manager"));
        }, actorId.toBytes());
    }

    @Override
    public List<LineView> listLines(String projectId, String principalName) {
        return listLines(projectId, principalName, false);
    }

    @Override
    public List<LineView> listLines(String projectId, String principalName, boolean includeArchived) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId actorId = requireActor(principalName);
        authorizeContractRead(project, actorId);
        requireProjectNotArchived(project);
        String sql = includeArchived ? SELECT_LINES_ALL : SELECT_LINES_ACTIVE;
        return jdbc().query(sql, (rs, rowNum) -> new LineView(
                ObjectId.fromBytes(rs.getBytes("line_id")).value(),
                rs.getString("name"),
                rs.getLong("head_rev"),
                new Sha256Digest(rs.getBytes("root_hash")).toHex()),
                project.toBytes());
    }

    @Override
    public CapabilitiesResponse capabilities(String projectId, String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId actorId = requireActor(principalName);
        ObjectId workspace = findProjectWorkspace(project);
        if (workspace == null) {
            // 与守卫口径一致：未登记项目统一 403，不暴露项目是否存在
            throw new AccessDeniedException("项目不存在或未登记");
        }
        // P2-07：一次查询拿到全部有效动作码，再与受控动作清单比对，避免逐 Action 判定
        Set<String> granted = new LinkedHashSet<>(jdbc().query(SELECT_GRANTED_ACTIONS,
                (rs, rowNum) -> rs.getString("action"),
                workspace.toBytes(), actorId.toBytes(), workspace.toBytes(), project.toBytes(),
                LocalDateTime.now(ZoneOffset.UTC)));
        List<String> actions = new ArrayList<>();
        for (Action action : Action.values()) {
            if (granted.contains(action.code())) {
                actions.add(action.code());
            }
        }
        return new CapabilitiesResponse(project.value(), actions);
    }

    @Override
    public SnapshotResponse snapshot(String projectId, String lineId, Long rev, String principalName) {
        return snapshot(projectId, lineId, rev, null, null, principalName);
    }

    @Override
    public SnapshotResponse snapshot(String projectId, String lineId, Long rev, Integer offset, Integer limit,
            String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId line = parseObjectId(lineId, FIELD_LINE_ID);
        // 分页参数先校验，避免无效参数进入存储读取
        int start = offset == null ? 0 : offset;
        if (start < 0) {
            throw new ChangeValidationException(FIELD_OFFSET, "offset 不能为负数");
        }
        if (limit != null && limit < 1) {
            throw new ChangeValidationException(FIELD_LIMIT, "limit 必须为正整数");
        }
        if (limit != null && limit > maxSnapshotObjects) {
            throw new SnapshotTooLargeException("limit 超过快照对象上限 " + maxSnapshotObjects);
        }
        ObjectId actorId = requireActor(principalName);
        authorizeContractRead(project, actorId);
        requireProjectNotArchived(project);
        requireLineNotArchived(project, line);

        RevisionStore store = revisionStore();
        Optional<LineHead> head = store.head(project, line);
        if (head.isEmpty()) {
            if (rev != null && rev != 0L) {
                throw new ChangeValidationException(FIELD_REV, "协作线尚无该版本（空线只有 rev=0）");
            }
            return new SnapshotResponse(project.value(), line.value(), 0L,
                    ObjectDigest.emptyRoot().toHex(), List.of());
        }
        LineHead current = head.get();
        // 先固定 targetRev，后续读取全部基于该固定 revision，分页期间并发写入不会混入其他版本
        long targetRev = rev == null ? current.rev() : rev;
        if (targetRev < 0 || targetRev > current.rev()) {
            throw new ChangeValidationException(FIELD_REV, "rev 超出当前水位 " + current.rev());
        }
        Sha256Digest rootHash = resolveRootHash(project, line, current, targetRev);
        // 无 limit 的请求仍受总量保护，最多多读一条用于判定溢出。
        List<StoredObject> page = store.loadPageAtRevision(project, line, targetRev,
                limit == null ? 0 : start, limit == null ? maxSnapshotObjects + 1 : limit);
        if (page.size() > maxSnapshotObjects) {
            throw new SnapshotTooLargeException("快照超过上限 " + maxSnapshotObjects + "，请分页读取");
        }
        List<SnapshotObject> objects = page.stream()
                .skip(limit == null ? start : 0)
                .map(ProjectQueryServiceImpl::toSnapshotObject)
                .toList();
        return new SnapshotResponse(project.value(), line.value(), targetRev, rootHash.toHex(), objects);
    }

    /** 指定 revision 的根摘要：当前水位取 head，0 为空根，其余取提交记录。 */
    private Sha256Digest resolveRootHash(ObjectId project, ObjectId line, LineHead head, long rev) {
        if (rev == head.rev()) {
            return head.rootHash();
        }
        if (rev == 0L) {
            return ObjectDigest.emptyRoot();
        }
        List<byte[]> roots = jdbc().query(SELECT_CHANGE_SET_ROOT,
                (rs, rowNum) -> rs.getBytes("root_hash"),
                project.toBytes(), line.toBytes(), rev);
        if (roots.isEmpty()) {
            throw new ChangeValidationException(FIELD_REV, "指定版本不存在: " + rev);
        }
        return new Sha256Digest(roots.get(0));
    }

    /** 存储读模型 → 快照对象：摘要与内容来自同一版本，扁平形态外层五键与 payload 平铺。 */
    private static SnapshotObject toSnapshotObject(StoredObject stored) {
        ObjectNode payload = stored.payload().deepCopy();
        IrObject irObject = IrObject.of(stored.kind(), stored.id(), stored.parentId(), stored.orderKey(), payload);
        ObjectNode flat = payload.deepCopy();
        flat.put("irVersion", irObject.irVersion());
        flat.put("id", stored.id().value());
        flat.put("kind", stored.kind().code());
        if (stored.parentId() == null) {
            flat.putNull("parentId");
        } else {
            flat.put("parentId", stored.parentId().value());
        }
        flat.put("orderKey", stored.orderKey());
        return new SnapshotObject(ObjectDigest.full(irObject).toHex(), flat);
    }

    private ObjectId findProjectWorkspace(ObjectId project) {
        List<byte[]> rows = jdbc().query(SELECT_PROJECT_WORKSPACE,
                (rs, rowNum) -> rs.getBytes("workspace_id"), project.toBytes());
        return rows.isEmpty() ? null : ObjectId.fromBytes(rows.get(0));
    }

    /** 项目存在且未归档；项目不存在统一 403（不暴露存在性），已归档返回 409 PROJECT_ARCHIVED。 */
    private void requireProjectNotArchived(ObjectId project) {
        List<Boolean> archived = jdbc().query(SELECT_PROJECT_STATE,
                (rs, rowNum) -> STATE_ARCHIVED.equals(rs.getString("state"))
                        || rs.getObject("archived_at") != null,
                project.toBytes());
        if (archived.isEmpty()) {
            throw new AccessDeniedException("项目不存在或未登记");
        }
        if (Boolean.TRUE.equals(archived.get(0))) {
            throw new ProjectArchivedException("项目已归档");
        }
    }

    /** 协作线存在且未归档；不存在时交由后续空线逻辑处理，已归档返回 409 LINE_ARCHIVED。 */
    private void requireLineNotArchived(ObjectId project, ObjectId line) {
        List<Boolean> archived = jdbc().query(SELECT_LINE_ARCHIVED,
                (rs, rowNum) -> rs.getObject("archived_at") != null,
                project.toBytes(), line.toBytes());
        if (!archived.isEmpty() && Boolean.TRUE.equals(archived.get(0))) {
            throw new LineArchivedException("协作线已归档");
        }
    }

    private void authorizeContractRead(ObjectId project, ObjectId actorId) {
        ProjectAccessGuard guard = accessGuardProvider.getIfAvailable();
        if (guard != null) {
            guard.checkContractRead(project, actorId);
        }
    }

    private ObjectId requireActor(String principalName) {
        UserDirectory directory = userDirectoryProvider.getIfAvailable();
        if (directory == null) {
            throw new IllegalStateException("UserDirectory 未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        return directory.requireByUsername(principalName).userId();
    }

    private JdbcTemplate jdbc() {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        if (jdbcTemplate == null) {
            throw new IllegalStateException("JdbcTemplate 未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        return jdbcTemplate;
    }

    private RevisionStore revisionStore() {
        RevisionStore store = revisionStoreProvider.getIfAvailable();
        if (store == null) {
            throw new IllegalStateException("RevisionStore 未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        return store;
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
}
