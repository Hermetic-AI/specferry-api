package io.specferry.apps.server.service.impl;

import io.specferry.apps.server.api.dto.AuditEventView;
import io.specferry.apps.server.api.dto.AuditPageResponse;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.service.AuditQueryService;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Action;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * 审计查询实现（P1-04）。
 *
 * <p>授权：指定 projectId 时经 {@code ProjectAccessGuard} 要求对该项目具备 {@code audit.read}；
 * 未指定时要求主体是该空间 ACTIVE 成员且持有 workspace 作用域的 {@code audit.read}（直接查
 * role_binding/role_action）。所有过滤条件参数化拼装，分页使用 LIMIT/OFFSET，默认按
 * (workspace_id, created_at) 索引过滤、created_at 倒序返回；不查询也不返回任何凭据或请求正文。
 */
@Service
public class AuditQueryServiceImpl implements AuditQueryService {

    private static final String FIELD_PROJECT_ID = "projectId";
    private static final String FIELD_WORKSPACE_ID = "workspaceId";
    private static final String FIELD_ACTOR_ID = "actorId";
    private static final String FIELD_RESOURCE_ID = "resourceId";
    private static final String FIELD_PAGE = "page";
    private static final String FIELD_SIZE = "size";
    private static final String FIELD_FROM = "from";
    private static final String MESSAGE_NOT_UUID = "必须是规范形式的 UUID v4";

    private static final int MAX_PAGE_SIZE = 100;
    private static final String STATE_ACTIVE = "ACTIVE";

    private static final String SELECT_PROJECT_WORKSPACE =
            "SELECT workspace_id FROM project WHERE id = ?";

    private static final String SELECT_ACTIVE_MEMBERSHIP =
            "SELECT COUNT(*) FROM workspace_member WHERE workspace_id = ? AND user_id = ? AND state = 'ACTIVE'";

    /** 未指定 workspaceId：取主体第一个 ACTIVE 成员空间（优先 default 空间）。 */
    private static final String SELECT_FIRST_ACTIVE_WORKSPACE =
            "SELECT wm.workspace_id FROM workspace_member wm"
                    + " JOIN workspace w ON w.id = wm.workspace_id AND w.state = 'ACTIVE'"
                    + " WHERE wm.user_id = ? AND wm.state = 'ACTIVE'"
                    + " ORDER BY CASE WHEN w.slug = 'default' THEN 0 ELSE 1 END, wm.joined_at ASC, w.id ASC"
                    + " LIMIT 1";

    /** workspace 作用域的 audit.read 绑定（未过期、角色归属同空间）。 */
    private static final String COUNT_WORKSPACE_AUDIT_READ =
            "SELECT COUNT(*) FROM role_binding rb"
                    + " JOIN role r ON r.id = rb.role_id AND r.workspace_id = rb.workspace_id"
                    + " JOIN role_action ra ON ra.role_id = rb.role_id AND ra.action = ?"
                    + " WHERE rb.workspace_id = ? AND rb.subject_type = 'user' AND rb.subject_id = ?"
                    + " AND rb.scope_type = 'workspace' AND rb.scope_id = ?"
                    + " AND (rb.expires_at IS NULL OR rb.expires_at > ?)";

    private static final String SELECT_AUDIT_COLUMNS =
            "SELECT event_id, workspace_id, project_id, actor_id, action, resource_type, resource_id,"
                    + " decision, reason_code, trace_id, created_at FROM audit_event";

    private final ObjectProvider<JdbcTemplate> jdbcTemplateProvider;
    private final ObjectProvider<UserDirectory> userDirectoryProvider;
    private final ObjectProvider<ProjectAccessGuard> accessGuardProvider;
    // docs/24 §4.2：平台管理员可查全部空间的审计；数据面的 audit.read 判定不经过这里。
    private final ObjectProvider<io.specferry.apps.server.auth.InstanceAdminGuard> instanceAdminGuardProvider;

    public AuditQueryServiceImpl(ObjectProvider<JdbcTemplate> jdbcTemplateProvider,
            ObjectProvider<UserDirectory> userDirectoryProvider,
            ObjectProvider<ProjectAccessGuard> accessGuardProvider,
            ObjectProvider<io.specferry.apps.server.auth.InstanceAdminGuard> instanceAdminGuardProvider) {
        this.jdbcTemplateProvider = jdbcTemplateProvider;
        this.userDirectoryProvider = userDirectoryProvider;
        this.accessGuardProvider = accessGuardProvider;
        this.instanceAdminGuardProvider = instanceAdminGuardProvider;
    }

    @Override
    public AuditPageResponse query(AuditFilter filter, String principalName) {
        if (filter == null) {
            throw new ChangeValidationException(FIELD_PAGE, "查询条件不能为空");
        }
        int page = filter.page();
        int size = filter.size();
        if (page < 0) {
            throw new ChangeValidationException(FIELD_PAGE, "page 不能为负数");
        }
        if (size < 1) {
            throw new ChangeValidationException(FIELD_SIZE, "size 必须为正整数");
        }
        if (size > MAX_PAGE_SIZE) {
            throw new ChangeValidationException(FIELD_SIZE, "size 不能超过 " + MAX_PAGE_SIZE);
        }
        if (filter.from() != null && filter.to() != null && filter.from().isAfter(filter.to())) {
            throw new ChangeValidationException(FIELD_FROM, "from 不能晚于 to");
        }

        ObjectId actorId = requireActor(principalName);
        io.specferry.apps.server.auth.InstanceAdminGuard instanceAdmin = instanceAdminGuardProvider.getIfAvailable();
        boolean platformAdmin = instanceAdmin != null && instanceAdmin.isAdmin(actorId);
        ObjectId project = blankToNull(filter.projectId()) == null ? null
                : parseObjectId(filter.projectId(), FIELD_PROJECT_ID);
        ObjectId workspace = blankToNull(filter.workspaceId()) == null ? null
                : parseObjectId(filter.workspaceId(), FIELD_WORKSPACE_ID);
        ObjectId actorFilter = blankToNull(filter.actorId()) == null ? null
                : parseObjectId(filter.actorId(), FIELD_ACTOR_ID);
        ObjectId resourceFilter = blankToNull(filter.resourceId()) == null ? null
                : parseObjectId(filter.resourceId(), FIELD_RESOURCE_ID);

        ObjectId effectiveWorkspace;
        boolean allWorkspaces = false;
        if (project != null) {
            // 指定项目：经守卫校验 audit.read（拒绝入审计）；平台管理员在管理面放行（docs/24 §4.2）
            ProjectAccessGuard guard = accessGuardProvider.getIfAvailable();
            if (guard != null && !platformAdmin) {
                guard.authorize(project, actorId, Action.AUDIT_READ);
            }
            effectiveWorkspace = findProjectWorkspace(project);
            if (effectiveWorkspace == null) {
                throw new AccessDeniedException("项目不存在或未登记");
            }
            if (workspace != null && !workspace.equals(effectiveWorkspace)) {
                throw new ChangeValidationException(FIELD_WORKSPACE_ID, "与项目所属空间不一致");
            }
        } else if (platformAdmin) {
            // 平台管理员：不指定空间时跨全部空间查询（docs/24 §4.3）
            effectiveWorkspace = workspace;
            allWorkspaces = workspace == null;
        } else {
            effectiveWorkspace = workspace != null ? workspace : resolveDefaultWorkspace(actorId);
            if (!isActiveWorkspaceMember(effectiveWorkspace, actorId)) {
                throw new AccessDeniedException("不是该空间的有效成员");
            }
            if (!hasWorkspaceAuditRead(effectiveWorkspace, actorId)) {
                throw new AccessDeniedException("没有查看审计日志的权限");
            }
        }

        List<Object> params = new ArrayList<>();
        StringBuilder where;
        if (allWorkspaces) {
            where = new StringBuilder(" WHERE 1 = 1");
        } else {
            where = new StringBuilder(" WHERE workspace_id = ?");
            params.add(effectiveWorkspace.toBytes());
        }
        if (project != null) {
            where.append(" AND project_id = ?");
            params.add(project.toBytes());
        }
        if (actorFilter != null) {
            where.append(" AND actor_id = ?");
            params.add(actorFilter.toBytes());
        }
        if (blankToNull(filter.action()) != null) {
            where.append(" AND action = ?");
            params.add(filter.action().trim());
        }
        if (blankToNull(filter.resourceType()) != null) {
            where.append(" AND resource_type = ?");
            params.add(filter.resourceType().trim());
        }
        if (resourceFilter != null) {
            where.append(" AND resource_id = ?");
            params.add(resourceFilter.toBytes());
        }
        if (blankToNull(filter.traceId()) != null) {
            where.append(" AND trace_id = ?");
            params.add(filter.traceId().trim());
        }
        if (filter.from() != null) {
            where.append(" AND created_at >= ?");
            params.add(toUtc(filter.from()));
        }
        if (filter.to() != null) {
            where.append(" AND created_at <= ?");
            params.add(toUtc(filter.to()));
        }

        Long total = jdbc().queryForObject("SELECT COUNT(*) FROM audit_event" + where, Long.class,
                params.toArray());

        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(size);
        pageParams.add((long) page * size);
        List<AuditEventView> items = jdbc().query(
                SELECT_AUDIT_COLUMNS + where + " ORDER BY created_at DESC, event_id DESC LIMIT ? OFFSET ?",
                (rs, rowNum) -> new AuditEventView(
                        ObjectId.fromBytes(rs.getBytes("event_id")).value(),
                        ObjectId.fromBytes(rs.getBytes("workspace_id")).value(),
                        rs.getBytes("project_id") == null ? null
                                : ObjectId.fromBytes(rs.getBytes("project_id")).value(),
                        ObjectId.fromBytes(rs.getBytes("actor_id")).value(),
                        rs.getString("action"),
                        rs.getString("resource_type"),
                        rs.getBytes("resource_id") == null ? null
                                : ObjectId.fromBytes(rs.getBytes("resource_id")).value(),
                        rs.getString("decision"),
                        rs.getString("reason_code"),
                        rs.getString("trace_id"),
                        rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC)),
                pageParams.toArray());
        return new AuditPageResponse(items, total == null ? 0L : total, page, size);
    }

    // ------------------------------------------------------------------
    // 内部辅助
    // ------------------------------------------------------------------

    private ObjectId findProjectWorkspace(ObjectId project) {
        List<byte[]> rows = jdbc().query(SELECT_PROJECT_WORKSPACE,
                (rs, rowNum) -> rs.getBytes("workspace_id"), project.toBytes());
        return rows.isEmpty() ? null : ObjectId.fromBytes(rows.get(0));
    }

    private ObjectId resolveDefaultWorkspace(ObjectId actorId) {
        List<byte[]> rows = jdbc().query(SELECT_FIRST_ACTIVE_WORKSPACE,
                (rs, rowNum) -> rs.getBytes("workspace_id"), actorId.toBytes());
        if (rows.isEmpty()) {
            throw new AccessDeniedException("当前用户没有可用的工作空间");
        }
        return ObjectId.fromBytes(rows.get(0));
    }

    private boolean isActiveWorkspaceMember(ObjectId workspaceId, ObjectId userId) {
        Long count = jdbc().queryForObject(SELECT_ACTIVE_MEMBERSHIP, Long.class,
                workspaceId.toBytes(), userId.toBytes());
        return count != null && count > 0;
    }

    private boolean hasWorkspaceAuditRead(ObjectId workspaceId, ObjectId userId) {
        Long count = jdbc().queryForObject(COUNT_WORKSPACE_AUDIT_READ, Long.class,
                Action.AUDIT_READ.code(), workspaceId.toBytes(), userId.toBytes(),
                workspaceId.toBytes(), LocalDateTime.now(ZoneOffset.UTC));
        return count != null && count > 0;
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

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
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

    private static LocalDateTime toUtc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
