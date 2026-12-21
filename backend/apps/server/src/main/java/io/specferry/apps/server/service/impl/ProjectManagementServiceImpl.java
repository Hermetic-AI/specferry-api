package io.specferry.apps.server.service.impl;

import io.specferry.apps.server.api.dto.LineNameRequestDto;
import io.specferry.apps.server.api.dto.LineView;
import io.specferry.apps.server.api.dto.ProjectArchiveResponse;
import io.specferry.apps.server.api.dto.ProjectCreateRequestDto;
import io.specferry.apps.server.api.dto.ProjectCreatedResponse;
import io.specferry.apps.server.api.dto.ProjectUpdateRequestDto;
import io.specferry.apps.server.api.dto.ProjectView;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.LineArchivedException;
import io.specferry.apps.server.service.LineConflictException;
import io.specferry.apps.server.service.ProjectArchivedException;
import io.specferry.apps.server.service.ProjectConflictException;
import io.specferry.apps.server.service.ProjectManagementService;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.LineNotFoundException;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.policy.Action;
import io.specferry.core.policy.AuditSink;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Supplier;

/**
 * 项目与协作线生命周期管理实现（P1-03）。
 *
 * <p>创建项目：校验有效空间管理员身份 → 同空间 slug 预检（重复返回 409 PROJECT_CONFLICT，避免重复点击产生多个项目；并发由
 * {@code uq_project} 唯一键兜底映射 409）→ 单事务内插入 project 与默认协作线 main（head_rev=0、
 * 空线根）。写入成功后记录审计。
 *
 * <p>授权：项目资料修改/归档/恢复要求 {@code member.manage}，项目 owner 直接放行（普通管理员与
 * owner 均可操作）；协作线建线/改名/归档要求 {@code contract.write}（管理员与开发者皆可）。
 * 归档项目拒绝资料修改与协作线写入/改名（409 PROJECT_ARCHIVED）；归档线拒绝改名（409 LINE_ARCHIVED）。
 *
 * <p>各协作者经 {@link ObjectProvider} 延迟解析，与既有 service 实现口径一致。
 */
@Service
public class ProjectManagementServiceImpl implements ProjectManagementService {

    private static final String FIELD_PROJECT_ID = "projectId";
    private static final String FIELD_LINE_ID = "lineId";
    private static final String FIELD_WORKSPACE_ID = "workspaceId";
    private static final String FIELD_SLUG = "slug";
    private static final String FIELD_DISPLAY_NAME = "displayName";
    private static final String FIELD_NAME = "name";
    private static final String MESSAGE_NOT_UUID = "必须是规范形式的 UUID v4";

    private static final String STATE_ACTIVE = "ACTIVE";
    private static final String STATE_ARCHIVED = "ARCHIVED";
    private static final String DEFAULT_LINE_NAME = "main";

    private static final String SELECT_PROJECT_BY_SLUG =
            "SELECT id FROM project WHERE workspace_id = ? AND slug = ?";

    private static final String SELECT_PROJECT_BY_SLUG_EXCLUDING =
            "SELECT id FROM project WHERE workspace_id = ? AND slug = ? AND id <> ?";

    private static final String SELECT_ACTIVE_MEMBERSHIP =
            "SELECT wm.workspace_id FROM workspace_member wm"
                    + " JOIN workspace w ON w.id = wm.workspace_id AND w.state = 'ACTIVE'"
                    + " WHERE wm.workspace_id = ? AND wm.user_id = ? AND wm.state = 'ACTIVE'";

    /** 未指定 workspaceId：取当前用户第一个可管理空间（持有任一空间权限），优先 default 空间。 */
    private static final String SELECT_FIRST_ACTIVE_WORKSPACE =
            "SELECT wm.workspace_id FROM workspace_member wm"
                    + " JOIN workspace w ON w.id = wm.workspace_id AND w.state = 'ACTIVE'"
                    + " WHERE wm.user_id = ? AND wm.state = 'ACTIVE'"
                    + " AND " + WorkspaceRoles.MANAGE_ANY
                    + " ORDER BY CASE WHEN w.slug = 'default' THEN 0 ELSE 1 END, wm.joined_at ASC, w.id ASC"
                    + " LIMIT 1";

    private static final String INSERT_PROJECT =
            "INSERT INTO project(id, workspace_id, slug, display_name, state, archived_at, owner_id)"
                    + " VALUES (?, ?, ?, ?, ?, NULL, ?)";

    private static final String SELECT_PROJECT_ROW =
            "SELECT workspace_id, slug, display_name, state, owner_id, archived_at FROM project WHERE id = ? AND state <> 'DELETED'";

    private static final String UPDATE_PROJECT =
            "UPDATE project SET slug = ?, display_name = ? WHERE id = ?";

    private static final String UPDATE_PROJECT_DISPLAY_NAME =
            "UPDATE project SET display_name = ? WHERE id = ?";

    private static final String UPDATE_PROJECT_ARCHIVE =
            "UPDATE project SET state = ?, archived_at = ? WHERE id = ?";

    private static final String UPDATE_PROJECT_RESTORE =
            "UPDATE project SET state = ?, archived_at = NULL WHERE id = ?";

    private static final String SELECT_SYNC_BINDING_COUNT =
            "SELECT COUNT(*) FROM sync_binding WHERE project_id = ?";

    private static final String SELECT_DOC_RELEASE_COUNT =
            "SELECT COUNT(*) FROM doc_release WHERE project_id = ?";

    private static final String SELECT_LINE_ROW =
            "SELECT name, head_rev, root_hash, archived_at FROM project_line"
                    + " WHERE project_id = ? AND line_id = ?";

    private static final String SELECT_LINE_NAME_CONFLICT =
            "SELECT line_id FROM project_line WHERE project_id = ? AND name = ? AND line_id <> ?";

    private static final String UPDATE_LINE_NAME =
            "UPDATE project_line SET name = ? WHERE project_id = ? AND line_id = ?";

    private static final String UPDATE_LINE_ARCHIVE =
            "UPDATE project_line SET archived_at = ? WHERE project_id = ? AND line_id = ?";

    private final ObjectProvider<JdbcTemplate> jdbcTemplateProvider;
    private final ObjectProvider<UserDirectory> userDirectoryProvider;
    private final ObjectProvider<ProjectAccessGuard> accessGuardProvider;
    private final ObjectProvider<RevisionStore> revisionStoreProvider;
    private final ObjectProvider<AuditSink> auditSinkProvider;
    private final ObjectProvider<PlatformTransactionManager> transactionManagerProvider;

    public ProjectManagementServiceImpl(ObjectProvider<JdbcTemplate> jdbcTemplateProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider,
            ObjectProvider<RevisionStore> revisionStoreProvider,
            ObjectProvider<AuditSink> auditSinkProvider,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider) {
        this.jdbcTemplateProvider = jdbcTemplateProvider;
        this.userDirectoryProvider = userDirectoryProvider;
        this.accessGuardProvider = accessGuardProvider;
        this.revisionStoreProvider = revisionStoreProvider;
        this.auditSinkProvider = auditSinkProvider;
        this.transactionManagerProvider = transactionManagerProvider;
    }

    @Override
    public ProjectCreatedResponse createProject(ProjectCreateRequestDto request, String principalName) {
        if (request == null) {
            throw new ChangeValidationException(FIELD_SLUG, "请求体不能为空");
        }
        String slug = requireText(request.slug(), FIELD_SLUG, 160);
        String displayName = request.displayName() == null || request.displayName().isBlank()
                ? slug : requireText(request.displayName(), FIELD_DISPLAY_NAME, 255);
        ObjectId requestedWorkspace = request.workspaceId() == null || request.workspaceId().isBlank()
                ? null : parseObjectId(request.workspaceId(), FIELD_WORKSPACE_ID);
        ObjectId actorId = requireActor(principalName);
        ObjectId workspaceId = resolveCreationWorkspace(actorId, requestedWorkspace);

        // 同空间 slug 已存在时明确返回 409（说明已存在），保证重复点击/重复提交只创建一个项目；
        // 并发场景由 uq_project(workspace_id, slug) 唯一键兜底映射同一错误码
        List<byte[]> existing = jdbc().query(SELECT_PROJECT_BY_SLUG,
                (rs, rowNum) -> rs.getBytes("id"), workspaceId.toBytes(), slug);
        if (!existing.isEmpty()) {
            throw new ProjectConflictException("项目 slug 已存在: " + slug);
        }

        ObjectId projectId = ObjectId.newId();
        ObjectId defaultLineId = ObjectId.newId();
        String finalDisplayName = displayName;
        inTransaction(() -> {
            lockActiveSpace(workspaceId, actorId);
            resolveCreationWorkspace(actorId, workspaceId);
            try {
                jdbc().update(INSERT_PROJECT, projectId.toBytes(), workspaceId.toBytes(), slug,
                        finalDisplayName, STATE_ACTIVE, actorId.toBytes());
            } catch (DataIntegrityViolationException e) {
                throw new ProjectConflictException("项目 slug 已存在: " + slug);
            }
            try {
                // 与 project 插入处于同一事务：默认协作线创建失败时整体回滚
                revisionStore().createLine(projectId, defaultLineId, DEFAULT_LINE_NAME);
            } catch (IllegalArgumentException e) {
                throw new LineConflictException("默认协作线创建失败: " + e.getMessage());
            }
            return null;
        });

        ManagementAudit.record(auditSinkProvider, workspaceId, projectId, actorId,
                ManagementAudit.ACTION_PROJECT_CREATE, ManagementAudit.RESOURCE_PROJECT, projectId,
                "PROJECT_CREATED");
        return new ProjectCreatedResponse(projectId.value(), workspaceId.value(), slug, finalDisplayName,
                STATE_ACTIVE, defaultLineId.value(), DEFAULT_LINE_NAME, 0L,
                ObjectDigest.emptyRoot().toHex());
    }

    @Override
    @Transactional
    public ProjectView updateProject(String projectId, ProjectUpdateRequestDto request, String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId actorId = requireActor(principalName);
        ProjectRow row = requireProjectForManage(project, actorId);
        authorizeProjectManage(project, actorId, row);
        if (isArchived(row)) {
            throw new ProjectArchivedException("项目已归档，请先恢复后再修改");
        }
        boolean hasDisplayName = request != null && request.displayName() != null;
        boolean hasSlug = request != null && request.slug() != null;
        if (!hasDisplayName && !hasSlug) {
            throw new ChangeValidationException(FIELD_DISPLAY_NAME, "至少需要提供 displayName 或 slug 之一");
        }
        String newDisplayName = hasDisplayName
                ? requireText(request.displayName(), FIELD_DISPLAY_NAME, 255)
                : (row.displayName() != null ? row.displayName() : row.slug());
        String newSlug = hasSlug ? requireText(request.slug(), FIELD_SLUG, 160) : row.slug();

        if (hasSlug && !newSlug.equals(row.slug())) {
            List<byte[]> conflict = jdbc().query(SELECT_PROJECT_BY_SLUG_EXCLUDING,
                    (rs, rowNum) -> rs.getBytes("id"),
                    row.workspaceId().toBytes(), newSlug, project.toBytes());
            if (!conflict.isEmpty()) {
                throw new ProjectConflictException("项目 slug 已存在: " + newSlug);
            }
            try {
                jdbc().update(UPDATE_PROJECT, newSlug, newDisplayName, project.toBytes());
            } catch (DataIntegrityViolationException e) {
                throw new ProjectConflictException("项目 slug 已存在: " + newSlug);
            }
        } else {
            jdbc().update(UPDATE_PROJECT_DISPLAY_NAME, newDisplayName, project.toBytes());
        }

        ManagementAudit.record(auditSinkProvider, row.workspaceId(), project, actorId,
                ManagementAudit.ACTION_PROJECT_UPDATE, ManagementAudit.RESOURCE_PROJECT, project,
                "PROJECT_UPDATED");
        return new ProjectView(project.value(), row.workspaceId().value(), newSlug, newDisplayName);
    }

    @Override
    @Transactional
    public ProjectArchiveResponse archiveProject(String projectId, String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId actorId = requireActor(principalName);
        ProjectRow row = requireProjectForManage(project, actorId);
        authorizeProjectManage(project, actorId, row);

        // 归档前统计关联资源数量，便于前端提示影响面
        long syncBindingCount = count(SELECT_SYNC_BINDING_COUNT, project);
        long releaseCount = count(SELECT_DOC_RELEASE_COUNT, project);

        Instant archivedAt;
        if (isArchived(row)) {
            // 幂等：已归档时返回原归档时间，不重复写审计
            archivedAt = row.archivedAt() == null ? Instant.now() : toInstant(row.archivedAt());
        } else {
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            jdbc().update(UPDATE_PROJECT_ARCHIVE, STATE_ARCHIVED, now, project.toBytes());
            archivedAt = toInstant(now);
            ManagementAudit.record(auditSinkProvider, row.workspaceId(), project, actorId,
                    ManagementAudit.ACTION_PROJECT_ARCHIVE, ManagementAudit.RESOURCE_PROJECT, project,
                    "PROJECT_ARCHIVED");
        }
        return new ProjectArchiveResponse(project.value(), STATE_ARCHIVED, archivedAt,
                syncBindingCount, releaseCount);
    }

    @Override
    @Transactional
    public ProjectView restoreProject(String projectId, String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId actorId = requireActor(principalName);
        ProjectRow row = requireProjectForManage(project, actorId);
        authorizeProjectManage(project, actorId, row);
        if (isArchived(row)) {
            jdbc().update(UPDATE_PROJECT_RESTORE, STATE_ACTIVE, project.toBytes());
            ManagementAudit.record(auditSinkProvider, row.workspaceId(), project, actorId,
                    ManagementAudit.ACTION_PROJECT_RESTORE, ManagementAudit.RESOURCE_PROJECT, project,
                    "PROJECT_RESTORED");
        }
        String displayName = row.displayName() != null ? row.displayName() : row.slug();
        return new ProjectView(project.value(), row.workspaceId().value(), row.slug(), displayName);
    }

    @Override
    @Transactional
    public void deleteProject(String projectId, String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId actor = requireActor(principalName);
        ProjectRow row = requireProjectForManage(project, actor);
        authorizeProjectManage(project, actor, row);
        if (!STATE_ARCHIVED.equals(row.state())) {
            throw new ProjectConflictException("请先归档项目");
        }
        jdbc().update("UPDATE project SET state='DELETED', slug=? WHERE id=?",
                "~deleted-" + project.value(), project.toBytes());
        jdbc().update("DELETE FROM role_binding WHERE workspace_id=? AND scope_type='project' AND scope_id=?",
                row.workspaceId().toBytes(), project.toBytes());
        ManagementAudit.record(auditSinkProvider, row.workspaceId(), project, actor,
                ManagementAudit.ACTION_PROJECT_DELETE, ManagementAudit.RESOURCE_PROJECT, project, "PROJECT_DELETED");
    }

    @Override
    public LineView createLine(String projectId, LineNameRequestDto request, String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId actorId = requireActor(principalName);
        authorizeContractWrite(project, actorId);
        ProjectRow row = requireProjectRow(project);
        ensureActive(row);
        String name = requireText(request == null ? null : request.name(), FIELD_NAME, 160);

        ObjectId lineId = ObjectId.newId();
        try {
            revisionStore().createLine(project, lineId, name);
        } catch (IllegalArgumentException e) {
            throw new LineConflictException(e.getMessage() != null ? e.getMessage() : "协作线名称已存在: " + name);
        } catch (DataIntegrityViolationException e) {
            throw new LineConflictException("协作线名称已存在: " + name);
        }
        ManagementAudit.record(auditSinkProvider, row.workspaceId(), project, actorId,
                ManagementAudit.ACTION_LINE_CREATE, ManagementAudit.RESOURCE_LINE, lineId, "LINE_CREATED");
        return new LineView(lineId.value(), name, 0L, ObjectDigest.emptyRoot().toHex());
    }

    @Override
    public LineView renameLine(String projectId, String lineId, LineNameRequestDto request, String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId line = parseObjectId(lineId, FIELD_LINE_ID);
        ObjectId actorId = requireActor(principalName);
        authorizeContractWrite(project, actorId);
        ProjectRow row = requireProjectRow(project);
        ensureActive(row);
        String name = requireText(request == null ? null : request.name(), FIELD_NAME, 160);

        LineRow lineRow = requireLine(project, line);
        if (lineRow.archivedAt() != null) {
            throw new LineArchivedException("协作线已归档，不允许改名");
        }
        if (name.equals(lineRow.name())) {
            return new LineView(line.value(), name, lineRow.headRev(), lineRow.rootHashHex());
        }
        List<byte[]> conflict = jdbc().query(SELECT_LINE_NAME_CONFLICT,
                (rs, rowNum) -> rs.getBytes("line_id"), project.toBytes(), name, line.toBytes());
        if (!conflict.isEmpty()) {
            throw new LineConflictException("协作线名称已存在: " + name);
        }
        try {
            jdbc().update(UPDATE_LINE_NAME, name, project.toBytes(), line.toBytes());
        } catch (DataIntegrityViolationException e) {
            throw new LineConflictException("协作线名称已存在: " + name);
        }
        ManagementAudit.record(auditSinkProvider, row.workspaceId(), project, actorId,
                ManagementAudit.ACTION_LINE_RENAME, ManagementAudit.RESOURCE_LINE, line, "LINE_RENAMED");
        return new LineView(line.value(), name, lineRow.headRev(), lineRow.rootHashHex());
    }

    @Override
    public LineView archiveLine(String projectId, String lineId, String principalName) {
        ObjectId project = parseObjectId(projectId, FIELD_PROJECT_ID);
        ObjectId line = parseObjectId(lineId, FIELD_LINE_ID);
        ObjectId actorId = requireActor(principalName);
        authorizeContractWrite(project, actorId);
        ProjectRow row = requireProjectRow(project);
        ensureActive(row);

        LineRow lineRow = requireLine(project, line);
        if (lineRow.archivedAt() != null) {
            // 幂等：已归档线直接返回当前视图，不重复写审计
            return new LineView(line.value(), lineRow.name(), lineRow.headRev(), lineRow.rootHashHex());
        }
        jdbc().update(UPDATE_LINE_ARCHIVE, LocalDateTime.now(ZoneOffset.UTC), project.toBytes(), line.toBytes());
        ManagementAudit.record(auditSinkProvider, row.workspaceId(), project, actorId,
                ManagementAudit.ACTION_LINE_ARCHIVE, ManagementAudit.RESOURCE_LINE, line, "LINE_ARCHIVED");
        return new LineView(line.value(), lineRow.name(), lineRow.headRev(), lineRow.rootHashHex());
    }

    // ------------------------------------------------------------------
    // 内部辅助
    // ------------------------------------------------------------------

    private void lockActiveSpace(ObjectId workspace, ObjectId actor) {
        if (jdbc().queryForList(SELECT_ACTIVE_MEMBERSHIP + " FOR UPDATE",
                workspace.toBytes(), actor.toBytes()).isEmpty()) {
            throw new AccessDeniedException("该空间已归档或成员身份无效");
        }
    }

    private ObjectId resolveCreationWorkspace(ObjectId actorId, ObjectId requestedWorkspace) {
        if (requestedWorkspace != null) {
            // docs/24 §4.2 第二批：新建项目按空间权限码判定，不再按「角色名叫 admin」
            List<byte[]> rows = jdbc().query(SELECT_ACTIVE_MEMBERSHIP + " AND "
                            + WorkspaceRoles.hasSpaceAction(Action.PROJECT_CREATE.code()),
                    (rs, rowNum) -> rs.getBytes("workspace_id"),
                    requestedWorkspace.toBytes(), actorId.toBytes());
            if (rows.isEmpty()) {
                throw new AccessDeniedException("需要「新建项目」权限");
            }
            return requestedWorkspace;
        }
        List<byte[]> rows = jdbc().query(SELECT_FIRST_ACTIVE_WORKSPACE,
                (rs, rowNum) -> rs.getBytes("workspace_id"), actorId.toBytes());
        if (rows.isEmpty()) {
            throw new AccessDeniedException("当前用户没有可管理的工作空间");
        }
        return ObjectId.fromBytes(rows.get(0));
    }

    /** 查询项目行；项目不存在时交守卫记录拒绝审计并抛 403（不暴露存在性）。 */
    private ProjectRow requireProjectForManage(ObjectId project, ObjectId actorId) {
        List<ProjectRow> rows = jdbc().query(SELECT_PROJECT_ROW, ProjectManagementServiceImpl::mapProjectRow,
                project.toBytes());
        if (rows.isEmpty()) {
            ProjectAccessGuard guard = accessGuardProvider.getIfAvailable();
            if (guard != null) {
                guard.authorize(project, actorId, Action.MEMBER_MANAGE);
            }
            throw new AccessDeniedException("项目不存在或未登记");
        }
        // 与空间归档保持相同的加锁顺序，避免并发恢复已删除的项目。
        lockActiveSpace(rows.get(0).workspaceId(), actorId);
        List<ProjectRow> locked = jdbc().query(SELECT_PROJECT_ROW + " FOR UPDATE",
                ProjectManagementServiceImpl::mapProjectRow, project.toBytes());
        if (locked.isEmpty()) throw new AccessDeniedException("项目不存在或未登记");
        return locked.get(0);
    }

    private ProjectRow requireProjectRow(ObjectId project) {
        List<ProjectRow> rows = jdbc().query(SELECT_PROJECT_ROW, ProjectManagementServiceImpl::mapProjectRow,
                project.toBytes());
        if (rows.isEmpty()) {
            throw new AccessDeniedException("项目不存在或未登记");
        }
        return rows.get(0);
    }

    /** 项目管理授权：项目 owner 直接允许，其余要求 member.manage（管理员具备全部权限）。 */
    private void authorizeProjectManage(ObjectId project, ObjectId actorId, ProjectRow row) {
        if (row.ownerId().equals(actorId)) {
            return;
        }
        ProjectAccessGuard guard = accessGuardProvider.getIfAvailable();
        if (guard == null) throw new AccessDeniedException("无法验证项目管理权限");
        guard.authorize(project, actorId, Action.MEMBER_MANAGE);
    }

    private void authorizeContractWrite(ObjectId project, ObjectId actorId) {
        ProjectAccessGuard guard = accessGuardProvider.getIfAvailable();
        if (guard != null) {
            guard.authorize(project, actorId, Action.CONTRACT_WRITE);
        }
    }

    private void ensureActive(ProjectRow row) {
        if (isArchived(row)) {
            throw new ProjectArchivedException("项目已归档");
        }
    }

    private LineRow requireLine(ObjectId project, ObjectId line) {
        List<LineRow> rows = jdbc().query(SELECT_LINE_ROW, (rs, rowNum) -> new LineRow(
                rs.getString("name"),
                rs.getLong("head_rev"),
                new Sha256Digest(rs.getBytes("root_hash")).toHex(),
                rs.getObject("archived_at", LocalDateTime.class)), project.toBytes(), line.toBytes());
        if (rows.isEmpty()) {
            throw new LineNotFoundException(project, line);
        }
        return rows.get(0);
    }

    private long count(String sql, ObjectId project) {
        Long count = jdbc().queryForObject(sql, Long.class, project.toBytes());
        return count == null ? 0L : count;
    }

    private static ProjectRow mapProjectRow(ResultSet rs, int rowNum) throws SQLException {
        return new ProjectRow(
                ObjectId.fromBytes(rs.getBytes("workspace_id")),
                rs.getString("slug"),
                rs.getString("display_name"),
                rs.getString("state"),
                ObjectId.fromBytes(rs.getBytes("owner_id")),
                rs.getObject("archived_at", LocalDateTime.class));
    }

    private static boolean isArchived(ProjectRow row) {
        return row.archivedAt() != null || STATE_ARCHIVED.equals(row.state());
    }

    private <T> T inTransaction(Supplier<T> action) {
        PlatformTransactionManager transactionManager = transactionManagerProvider.getIfAvailable();
        if (transactionManager == null) {
            return action.get();
        }
        return new TransactionTemplate(transactionManager).execute(status -> action.get());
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

    private static String requireText(String value, String field, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new ChangeValidationException(field, field + " 不能为空");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new ChangeValidationException(field, field + " 长度不能超过 " + maxLength);
        }
        return trimmed;
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    /** 项目行（含生命周期字段）。 */
    private record ProjectRow(ObjectId workspaceId, String slug, String displayName, String state,
            ObjectId ownerId, LocalDateTime archivedAt) {
    }

    /** 协作线行（名称、水位、根摘要与归档时间）。 */
    private record LineRow(String name, long headRev, String rootHashHex, LocalDateTime archivedAt) {
    }
}
