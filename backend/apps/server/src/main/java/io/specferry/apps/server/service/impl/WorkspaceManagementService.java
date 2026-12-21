package io.specferry.apps.server.service.impl;

import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.apps.server.auth.AuthSessionRegistry;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.WorkspaceConflictException;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Action;
import io.specferry.core.policy.AuditSink;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@Service
public class WorkspaceManagementService {
    public record Space(String workspaceId, String slug, String displayName, String state, boolean canManage) {}
    public record Project(String projectId, String workspaceId, String slug, String displayName, String state,
                          boolean canManage, boolean canRead) {}
    /** 成员行：spaceRole 是空间角色编码（空 = 空间成员），projectRole 是空间内项目角色编码（空 = 不授予）。 */
    public record Member(String userId, String username, String displayName, String spaceRole, String projectRole) {}

    // 空间权限按权限码判定（docs/24 §4.2 第二批），不再按「角色名叫 admin」。外层查询以 w、wm 表示空间和有效成员。
    private static final String SPACES = """
            SELECT w.id, w.slug, COALESCE(w.display_name, w.slug) label, w.state,
              %s AS manager
            FROM workspace w JOIN workspace_member wm ON wm.workspace_id=w.id
            WHERE wm.user_id=? AND wm.state='ACTIVE' AND w.state IN ('ACTIVE','ARCHIVED')
            """;
    private static final String PROJECTS = """
            SELECT p.id, p.slug, COALESCE(p.display_name, p.slug) label, p.state,
                   (p.owner_id=? OR MAX(IF(a.action='member.manage', 1, 0))) AS manager,
                   MAX(IF(a.action='contract.read', 1, 0)) AS readable
            FROM project p
            LEFT JOIN role_binding b ON b.workspace_id=p.workspace_id AND b.subject_type='user' AND b.subject_id=?
              AND ((b.scope_type='workspace' AND b.scope_id=p.workspace_id) OR (b.scope_type='project' AND b.scope_id=p.id))
              AND (b.expires_at IS NULL OR b.expires_at>UTC_TIMESTAMP(6))
            LEFT JOIN role r ON r.id=b.role_id AND r.workspace_id=p.workspace_id
            LEFT JOIN role_action a ON a.role_id=r.id
            WHERE p.workspace_id=? AND p.state IN ('ACTIVE','ARCHIVED')
            GROUP BY p.id, p.slug, p.display_name, p.state, p.owner_id
            HAVING manager OR (readable AND p.state='ACTIVE')
            ORDER BY p.state, p.slug
            """;
    /** 成员行带两个角色列：空间角色（kind=SPACE）与空间内项目角色（kind=PROJECT，继承）。 */
    private static final String MEMBERS = """
            SELECT m.user_id, u.display_name, i.subject,
              (SELECT GROUP_CONCAT(DISTINCT r.code) FROM role_binding b
                 JOIN role r ON r.id=b.role_id AND r.workspace_id=b.workspace_id
                 WHERE b.workspace_id=m.workspace_id AND b.subject_type='user' AND b.subject_id=m.user_id
                   AND b.scope_type='workspace' AND b.scope_id=m.workspace_id AND r.kind='SPACE'
                   AND (b.expires_at IS NULL OR b.expires_at>UTC_TIMESTAMP(6))) space_roles,
              (SELECT GROUP_CONCAT(DISTINCT r.code) FROM role_binding b
                 JOIN role r ON r.id=b.role_id AND r.workspace_id=b.workspace_id
                 WHERE b.workspace_id=m.workspace_id AND b.subject_type='user' AND b.subject_id=m.user_id
                   AND b.scope_type='workspace' AND b.scope_id=m.workspace_id AND r.kind='PROJECT'
                   AND (b.expires_at IS NULL OR b.expires_at>UTC_TIMESTAMP(6))) project_roles
            FROM workspace_member m JOIN user_account u ON m.user_id=u.id
            LEFT JOIN identity i ON i.user_id=u.id AND i.issuer=?
            WHERE m.workspace_id=? AND m.state='ACTIVE'
            GROUP BY m.user_id, u.display_name, i.subject ORDER BY u.display_name
            """;
    private final ObjectProvider<JdbcTemplate> database;
    private final ObjectProvider<UserDirectory> users;
    private final ObjectProvider<AuditSink> audit;
    private final ObjectProvider<AuthSessionRegistry> sessions;
    // docs/24 §4.2：平台管理员在管理面（空间、成员、角色）放行；数据面权限判定不经过这里。
    private final ObjectProvider<io.specferry.apps.server.auth.InstanceAdminGuard> platformAdmins;
    // 项目专属角色的管理另接受项目管理员（member.manage）。
    private final ObjectProvider<io.specferry.apps.server.auth.ProjectAccessGuard> accessGuards;

    public WorkspaceManagementService(ObjectProvider<JdbcTemplate> database, ObjectProvider<UserDirectory> users,
                                      ObjectProvider<AuditSink> audit, ObjectProvider<AuthSessionRegistry> sessions,
                                      ObjectProvider<io.specferry.apps.server.auth.InstanceAdminGuard> platformAdmins,
                                      ObjectProvider<io.specferry.apps.server.auth.ProjectAccessGuard> accessGuards) {
        this.sessions = sessions;
        this.database = database;
        this.users = users;
        this.audit = audit;
        this.platformAdmins = platformAdmins;
        this.accessGuards = accessGuards;
    }

    private JdbcTemplate db() { return database.getObject(); }
    private ObjectId actor(String name) { return users.getObject().requireByUsername(name).userId(); }

    private boolean isPlatformAdmin(ObjectId actorId) {
        io.specferry.apps.server.auth.InstanceAdminGuard guard = platformAdmins.getIfAvailable();
        return guard != null && guard.isAdmin(actorId);
    }

    private static ObjectId parse(String id) {
        try {
            return ObjectId.of(id);
        } catch (IllegalArgumentException e) {
            throw new ChangeValidationException("id", "无效的 ID");
        }
    }

    private List<Space> spaces(String predicate, String suffix, Object... args) {
        return db().query(SPACES.formatted(predicate) + suffix,
                (rs, i) -> new Space(ObjectId.fromBytes(rs.getBytes("id")).value(),
                        rs.getString("slug"), rs.getString("label"), rs.getString("state"), rs.getBoolean("manager")), args);
    }

    public List<Space> list(String name) {
        ObjectId actor = actor(name);
        if (isPlatformAdmin(actor)) {
            // 平台管理员看全部空间（含已归档），都能管理（docs/24 §4.2）
            return db().query("SELECT w.id, w.slug, COALESCE(w.display_name, w.slug) label, w.state, TRUE AS manager"
                            + " FROM workspace w WHERE w.state IN ('ACTIVE','ARCHIVED')"
                            + " ORDER BY w.state, w.slug='default' DESC, w.slug",
                    (rs, i) -> new Space(ObjectId.fromBytes(rs.getBytes("id")).value(), rs.getString("slug"),
                            rs.getString("label"), rs.getString("state"), true));
        }
        return spaces(WorkspaceRoles.MANAGE_ANY,
                " HAVING w.state='ACTIVE' OR manager ORDER BY w.state, w.slug='default' DESC, w.slug",
                actor.toBytes());
    }

    /**
     * 按空间权限码取空间行（docs/24 §4.2）。action 为 null 时只要求是有效成员（不要求管理权）。
     * 平台管理员走管理面放行分支。
     */
    private Space require(ObjectId actor, ObjectId id, String action, boolean lock) {
        String predicate = action == null ? "TRUE" : WorkspaceRoles.hasSpaceAction(action);
        if (isPlatformAdmin(actor)) {
            List<Space> rows = db().query("SELECT w.id, w.slug, COALESCE(w.display_name, w.slug) label, w.state, TRUE AS manager"
                            + " FROM workspace w WHERE w.id=?" + (lock ? " FOR UPDATE" : ""),
                    (rs, i) -> new Space(ObjectId.fromBytes(rs.getBytes("id")).value(), rs.getString("slug"),
                            rs.getString("label"), rs.getString("state"), true), id.toBytes());
            if (rows.isEmpty()) throw new AccessDeniedException("无空间管理权限");
            return rows.get(0);
        }
        List<Space> rows = spaces(predicate, " AND w.id=?" + (lock ? " FOR UPDATE" : ""), actor.toBytes(), id.toBytes());
        if (rows.isEmpty() || (action != null && !rows.get(0).canManage())) throw new AccessDeniedException("无空间管理权限");
        return rows.get(0);
    }

    private static void active(Space space) {
        if (!"ACTIVE".equals(space.state())) throw new WorkspaceConflictException("请先恢复空间");
    }

    private void log(ObjectId id, ObjectId actor, String action, ObjectId member) {
        ManagementAudit.record(audit, id, null, actor, "workspace." + action, member == null ? "workspace" : "member",
                member == null ? id : member, "WORKSPACE_" + action.toUpperCase(Locale.ROOT));
    }

    /** 同一账号并发登录时串行检查，避免重复创建。 */
    @Transactional
    public void ensurePersonalSpace(String name) {
        byte[] user = actor(name).toBytes();
        db().queryForObject("SELECT id FROM user_account WHERE id=? FOR UPDATE", byte[].class, user);
        if (db().queryForList("SELECT 1 FROM workspace_member m JOIN workspace w ON w.id=m.workspace_id"
                + " WHERE m.user_id=? AND m.state='ACTIVE' AND w.state='ACTIVE' LIMIT 1", user).isEmpty()) {
            insertSpace(ObjectId.fromBytes(user), "个人空间", "personal-" + java.util.UUID.randomUUID());
        }
    }

    @Transactional
    public Space create(String name, String displayName, String slug) {
        ObjectId actor = actor(name);
        // docs/24 待确认 5：新建空间留给平台管理员；存量空间管理员保留现状（「管理空间成员」是空间管理员的标志权限）
        if (!isPlatformAdmin(actor) && spaces(WorkspaceRoles.hasSpaceAction(Action.WORKSPACE_MEMBER_MANAGE.code()),
                " AND w.state='ACTIVE' LIMIT 1 FOR UPDATE", actor.toBytes()).isEmpty()) {
            throw new AccessDeniedException("仅有效空间的管理员可新建空间");
        }
        return insertSpace(actor, displayName, slug);
    }

    private Space insertSpace(ObjectId actor, String displayName, String slug) {
        ObjectId id = ObjectId.newId();
        if ("default".equals(slug)) throw new WorkspaceConflictException("default 为保留标识");
        try {
            db().update("INSERT INTO workspace(id, slug, display_name, state) VALUES (?,?,?,'ACTIVE')",
                    id.toBytes(), slug, displayName);
        } catch (DuplicateKeyException e) {
            throw new WorkspaceConflictException("空间标识已被使用");
        }
        WorkspaceRoles.ensure(db(), id, "developer");
        WorkspaceRoles.ensure(db(), id, WorkspaceRoles.ROLE_SPACE_ADMIN);
        addMember(id, actor, "admin", null);
        log(id, actor, "create", null);
        return new Space(id.value(), slug, displayName, "ACTIVE", true);
    }

    @Transactional
    public Space edit(String name, String key, String displayName, String slug) {
        ObjectId actor = actor(name), id = parse(key);
        Space space = require(actor, id, Action.WORKSPACE_UPDATE.code(), true);
        active(space);
        if ("default".equals(space.slug()) != "default".equals(slug)) throw new WorkspaceConflictException("不能修改默认空间标识");
        try {
            db().update("UPDATE workspace SET display_name=?, slug=? WHERE id=?", displayName, slug, id.toBytes());
        } catch (DuplicateKeyException e) {
            throw new WorkspaceConflictException("空间标识已被使用");
        }
        log(id, actor, "update", null);
        return new Space(key, slug, displayName, "ACTIVE", true);
    }

    @Transactional
    public void transition(String name, String key, String state) {
        ObjectId actor = actor(name), id = parse(key);
        // 空间归档、恢复与删除沿用「修改空间设置」权限，存量空间管理员行为不变（docs/24 §2）
        Space space = require(actor, id, Action.WORKSPACE_UPDATE.code(), true);
        if ("default".equals(space.slug())) throw new WorkspaceConflictException("默认空间不可归档或删除");
        if ("ARCHIVED".equals(state)) {
            active(space);
            if (!db().queryForList("SELECT id FROM project WHERE workspace_id=? AND state='ACTIVE' LIMIT 1 FOR UPDATE",
                    id.toBytes()).isEmpty()) throw new WorkspaceConflictException("请先归档空间内全部项目");
        } else {
            if (!"ARCHIVED".equals(space.state())) throw new WorkspaceConflictException("请先归档空间");
            if ("DELETED".equals(state) && !db().queryForList("SELECT id FROM project WHERE workspace_id=? AND state<>'DELETED' LIMIT 1 FOR UPDATE",
                    id.toBytes()).isEmpty()) throw new WorkspaceConflictException("空间仍包含项目，无法删除");
        }
        if ("DELETED".equals(state)) {
            db().update("DELETE FROM role_binding WHERE workspace_id=?", id.toBytes());
            db().update("UPDATE workspace_member SET state='DISABLED' WHERE workspace_id=?", id.toBytes());
        }
        // 逻辑删除保留审计关联，释放旧标识。
        db().update("UPDATE workspace SET state=?, slug=? WHERE id=?", state,
                "DELETED".equals(state) ? "~deleted-" + key : space.slug(), id.toBytes());
        log(id, actor, switch (state) { case "ACTIVE" -> "restore"; case "ARCHIVED" -> "archive"; default -> "delete"; }, null);
    }

    public List<Project> projects(String name, String key) {
        ObjectId actor = actor(name), id = parse(key);
        active(require(actor, id, null, false));
        return db().query(PROJECTS,(rs, i) -> new Project(ObjectId.fromBytes(rs.getBytes("id")).value(), key,
                rs.getString("slug"), rs.getString("label"), rs.getString("state"), rs.getBoolean("manager"),
                rs.getBoolean("readable")), actor.toBytes(), actor.toBytes(), id.toBytes());
    }

    public List<Member> members(String name, String key) {
        ObjectId id = parse(key);
        active(require(actor(name), id, Action.WORKSPACE_MEMBER_MANAGE.code(), false));
        return db().query(MEMBERS,(rs, i) -> new Member(ObjectId.fromBytes(rs.getBytes("user_id")).value(),
                rs.getString("subject"), rs.getString("display_name"),
                firstCode(rs.getString("space_roles")), firstCode(rs.getString("project_roles"))),
                AuthSchema.ISSUER_LOCAL, id.toBytes());
    }

    private static String firstCode(String commaSeparated) {
        if (commaSeparated == null || commaSeparated.isBlank()) {
            return null;
        }
        return commaSeparated.split(",")[0];
    }

    /** 加入成员：spaceRole 是空间角色编码（空 = 空间成员），projectRole 是空间内项目角色（空 = 不授予）。 */
    private void addMember(ObjectId id, ObjectId user, String spaceRole, String projectRole) {
        db().update("INSERT INTO workspace_member(workspace_id, user_id, state, joined_at) VALUES (?,?,'ACTIVE', UTC_TIMESTAMP(6))"
                + " ON DUPLICATE KEY UPDATE state='ACTIVE', joined_at=UTC_TIMESTAMP(6)", id.toBytes(), user.toBytes());
        if (spaceRole != null && !spaceRole.isBlank()) {
            grantRole(db(), id, user, "SPACE", spaceRole);
        }
        if (projectRole != null && !projectRole.isBlank()) {
            grantRole(db(), id, user, "PROJECT", projectRole);
        }
    }

    /** 按 code 授予一条 workspace 作用域绑定；code 可以是内置角色或本空间的自定义角色，kind 必须匹配。 */
    private void grantRole(JdbcTemplate db, ObjectId workspaceId, ObjectId user, String kind, String code) {
        List<byte[]> roles = db.query("SELECT id FROM role WHERE workspace_id=? AND code=? AND kind=?",
                (rs, i) -> rs.getBytes(1), workspaceId.toBytes(), code, kind);
        if (roles.isEmpty()) throw new ChangeValidationException("role", "角色不存在或不属于这一层");
        db.update("INSERT INTO role_binding(workspace_id,subject_type,subject_id,scope_type,scope_id,role_id)"
                + " VALUES (?,'user',?,'workspace',?,?) ON DUPLICATE KEY UPDATE role_id=VALUES(role_id)",
                workspaceId.toBytes(), user.toBytes(), workspaceId.toBytes(), roles.get(0));
    }

    @Transactional
    public void add(String name, String key, String username, String spaceRole, String projectRole) {
        ObjectId actor = actor(name), id = parse(key);
        active(require(actor, id, Action.WORKSPACE_MEMBER_MANAGE.code(), true));
        List<byte[]> ids = db().query("SELECT u.id FROM user_account u JOIN identity i ON i.user_id=u.id"
                + " WHERE i.issuer=? AND i.subject=? AND u.state='ACTIVE'",(rs, i) -> rs.getBytes(1), AuthSchema.ISSUER_LOCAL, username);
        if (ids.isEmpty()) throw new ChangeValidationException("username", "未找到可用的平台账号");
        ObjectId user = ObjectId.fromBytes(ids.get(0));
        if (isMember(id, user)) throw new WorkspaceConflictException("该账号已加入空间，请直接修改角色");
        addMember(id, user, spaceRole, projectRole);
        log(id, actor, "member_add", user);
    }

    private boolean isMember(ObjectId id, ObjectId user) {
        return !db().queryForList("SELECT user_id FROM workspace_member WHERE workspace_id=? AND user_id=?"
                + " AND state='ACTIVE' FOR UPDATE", id.toBytes(), user.toBytes()).isEmpty();
    }

    /**
     * 调整成员的两个角色（docs/24 §4.3 第二批）。spaceRole / projectRole 传 null 表示清除对应角色
     * （空间成员 / 不授予）。角色变更后撤销该成员会话，对方重新登录生效。
     */
    @Transactional
    public void change(String name, String key, String target, String spaceRole, String projectRole) {
        ObjectId actor = actor(name), id = parse(key), user = parse(target);
        active(require(actor, id, Action.WORKSPACE_MEMBER_MANAGE.code(), true));
        if (user.equals(actor)) throw new WorkspaceConflictException("不能移除自己或修改自己的角色");
        if (!isMember(id, user)) throw new WorkspaceConflictException("成员已移除，请刷新");
        if (spaceRole != null && spaceRole.isBlank()) {
            spaceRole = null;
        }
        if (projectRole != null && projectRole.isBlank()) {
            projectRole = null;
        }
        deleteScopedBinding(id, user, "SPACE");
        deleteScopedBinding(id, user, "PROJECT");
        if (spaceRole != null) {
            grantRole(db(), id, user, "SPACE", spaceRole);
        }
        if (projectRole != null) {
            grantRole(db(), id, user, "PROJECT", projectRole);
        }
        log(id, actor, "member_update", user);
        // 与项目成员管理一致，撤权后使旧会话失效。事务回滚时不影响原会话。
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                sessions.ifAvailable(registry -> registry.revokeUser(user));
            }
        });
    }

    /** 移出空间（docs/24 §4.3）：撤销该空间全部角色并停用成员关系。 */
    @Transactional
    public void remove(String name, String key, String target) {
        ObjectId actor = actor(name), id = parse(key), user = parse(target);
        active(require(actor, id, Action.WORKSPACE_MEMBER_MANAGE.code(), true));
        if (user.equals(actor)) throw new WorkspaceConflictException("不能移除自己或修改自己的角色");
        if (!isMember(id, user)) throw new WorkspaceConflictException("成员已移除，请刷新");
        db().update("DELETE FROM role_binding WHERE workspace_id=? AND subject_type='user' AND subject_id=?"
                + " AND scope_type='workspace' AND scope_id=workspace_id", id.toBytes(), user.toBytes());
        db().update("UPDATE workspace_member SET state='DISABLED' WHERE workspace_id=? AND user_id=?",
                id.toBytes(), user.toBytes());
        log(id, actor, "member_remove", user);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                sessions.ifAvailable(registry -> registry.revokeUser(user));
            }
        });
    }

    /** 删除某一层（role.kind）的 workspace 作用域绑定。 */
    private void deleteScopedBinding(ObjectId id, ObjectId user, String kind) {
        db().update("DELETE b FROM role_binding b JOIN role r ON r.id=b.role_id AND r.workspace_id=b.workspace_id"
                        + " WHERE b.workspace_id=? AND b.subject_type='user' AND b.subject_id=?"
                        + " AND b.scope_type='workspace' AND b.scope_id=b.workspace_id AND r.kind=?",
                id.toBytes(), user.toBytes(), kind);
    }

    // ---------------- 角色清单与自定义角色（docs/24 §4.3 第二批） ----------------

    /** 角色视图。actions 是权限码清单；usage 是使用人数。 */
    public record RoleView(String id, String code, String displayName, String description, boolean builtin,
                           String kind, String projectId, String projectName, List<String> actions, long usage) {}

    /** 新建/修改角色入参。kind = SPACE（空间角色）或 PROJECT（项目角色）；projectId 非空表示只属于该项目的专属角色。 */
    public record RoleInput(String code, String kind, String displayName, String description, String projectId,
                            List<String> actions) {}

    private static final String SELECT_ROLES = """
            SELECT r.id, r.code, COALESCE(r.display_name, r.code) label, r.description, r.builtin, r.kind,
              r.project_id, COALESCE(p.display_name, p.slug) project_name,
              (SELECT GROUP_CONCAT(DISTINCT ra.action) FROM role_action ra WHERE ra.role_id = r.id) actions,
              (SELECT COUNT(DISTINCT b.subject_id) FROM role_binding b
                 WHERE b.role_id = r.id AND (b.expires_at IS NULL OR b.expires_at > UTC_TIMESTAMP(6))) usage_count
            FROM role r LEFT JOIN project p ON p.id = r.project_id
            WHERE r.workspace_id = ?
            """;

    public List<RoleView> roles(String name, String key, String kind, String projectId) {
        ObjectId actor = actor(name), id = parse(key);
        StringBuilder sql = new StringBuilder(SELECT_ROLES);
        List<Object> args = new ArrayList<>(List.of(id.toBytes()));
        if (kind != null && !kind.isBlank()) {
            sql.append(" AND r.kind = ?");
            args.add(kind);
        }
        if (projectId != null && !projectId.isBlank()) {
            sql.append(" AND (r.project_id = ? OR r.project_id IS NULL)");
            args.add(parse(projectId).toBytes());
        }
        sql.append(" ORDER BY r.builtin DESC, r.kind, r.code");
        return db().query(sql.toString(), (rs, i) -> new RoleView(
                ObjectId.fromBytes(rs.getBytes("id")).value(), rs.getString("code"), rs.getString("label"),
                rs.getString("description"), rs.getBoolean("builtin"), rs.getString("kind"),
                rs.getBytes("project_id") == null ? null : ObjectId.fromBytes(rs.getBytes("project_id")).value(),
                rs.getString("project_name"), toCodeList(rs.getString("actions")), rs.getLong("usage_count")),
                args.toArray());
    }

    @Transactional
    public RoleView createRole(String name, String key, RoleInput input) {
        ObjectId actor = actor(name), id = parse(key);
        String kind = roleKind(input);
        ObjectId projectId = validateRoleScope(actor, id, input, kind, true);
        String code = input.code() == null ? "" : input.code().trim();
        if (!code.matches("[a-z0-9][a-z0-9-]{1,63}")) {
            throw new ChangeValidationException("code", "角色编码须为 2–64 位小写字母、数字或短横线，以字母或数字开头");
        }
        Long exists = db().queryForObject("SELECT COUNT(*) FROM role WHERE workspace_id=? AND code=?",
                Long.class, id.toBytes(), code);
        if (exists != null && exists > 0) throw new WorkspaceConflictException("已有同名的角色编码");
        ObjectId roleId = ObjectId.newId();
        db().update("INSERT INTO role(workspace_id,id,code,builtin,kind,display_name,description,project_id)"
                        + " VALUES (?,?,?,FALSE,?,?,?,?)",
                id.toBytes(), roleId.toBytes(), code, kind, displayName(input), blankToNull(input.description()),
                projectId == null ? null : projectId.toBytes());
        insertRoleActions(roleId, kind, input.actions());
        auditRole(id, actor, kind, "role_create",
                "SPACE".equals(kind) ? "WORKSPACE_ROLE_UPDATED" : "PROJECT_ROLE_CREATED");
        return getRole(id, roleId);
    }

    @Transactional
    public RoleView updateRole(String name, String key, String roleId, RoleInput input) {
        ObjectId actor = actor(name), id = parse(key), rid = parse(roleId);
        RoleView existing = requireRole(id, rid);
        String kind = existing.kind();
        validateRoleScope(actor, id, input, kind, false);
        if (input.displayName() != null) {
            db().update("UPDATE role SET display_name=?, description=COALESCE(?, description) WHERE id=?",
                    displayName(input), input.description() == null ? null : blankToNull(input.description()), rid.toBytes());
        } else if (input.description() != null) {
            db().update("UPDATE role SET description=? WHERE id=?", blankToNull(input.description()), rid.toBytes());
        }
        if (input.actions() != null) {
            db().update("DELETE FROM role_action WHERE role_id=?", rid.toBytes());
            insertRoleActions(rid, kind, input.actions());
        }
        auditRole(id, actor, kind, "role_update",
                "SPACE".equals(kind) ? "WORKSPACE_ROLE_UPDATED" : "PROJECT_ROLE_UPDATED");
        return getRole(id, rid);
    }

    @Transactional
    public void deleteRole(String name, String key, String roleId) {
        ObjectId actor = actor(name), id = parse(key), rid = parse(roleId);
        RoleView existing = requireRole(id, rid);
        if (existing.builtin()) throw new WorkspaceConflictException("内置角色不能删除");
        Long usage = db().queryForObject("SELECT COUNT(*) FROM role_binding WHERE role_id=?", Long.class, rid.toBytes());
        if (usage != null && usage > 0) throw new WorkspaceConflictException("还有成员在使用这个角色，先调整成员再删除");
        db().update("DELETE FROM role_action WHERE role_id=?", rid.toBytes());
        db().update("DELETE FROM role WHERE id=?", rid.toBytes());
        auditRole(id, actor, existing.kind(), "role_update", "WORKSPACE_ROLE_UPDATED");
    }

    private RoleView getRole(ObjectId workspaceId, ObjectId roleId) {
        List<RoleView> rows = db().query(SELECT_ROLES + " AND r.id = ?",
                (rs, i) -> new RoleView(
                        ObjectId.fromBytes(rs.getBytes("id")).value(), rs.getString("code"), rs.getString("label"),
                        rs.getString("description"), rs.getBoolean("builtin"), rs.getString("kind"),
                        rs.getBytes("project_id") == null ? null : ObjectId.fromBytes(rs.getBytes("project_id")).value(),
                        rs.getString("project_name"), toCodeList(rs.getString("actions")), rs.getLong("usage_count")),
                workspaceId.toBytes(), roleId.toBytes());
        if (rows.isEmpty()) throw new WorkspaceConflictException("角色不存在");
        return rows.get(0);
    }

    /** 校验角色范围与授权：SPACE / 空间共用 PROJECT 走「管理空间角色」；项目专属另接受项目管理员。 */
    private ObjectId validateRoleScope(ObjectId actor, ObjectId workspaceId, RoleInput input, String kind,
            boolean withLock) {
        if (!"SPACE".equals(kind) && !"PROJECT".equals(kind)) {
            throw new ChangeValidationException("kind", "kind 只能是 SPACE 或 PROJECT");
        }
        ObjectId projectId = input.projectId() == null || input.projectId().isBlank()
                ? null : parse(input.projectId());
        if ("SPACE".equals(kind) && projectId != null) {
            throw new ChangeValidationException("projectId", "空间角色不能挂到项目上");
        }
        if (projectId != null) {
            Long owner = db().queryForObject("SELECT COUNT(*) FROM project WHERE id=? AND workspace_id=?",
                    Long.class, projectId.toBytes(), workspaceId.toBytes());
            if (owner == null || owner == 0) throw new ChangeValidationException("projectId", "项目不属于这个空间");
        }
        if (isPlatformAdmin(actor)) {
            return projectId;
        }
        // 空间管理员（管理空间角色）
        List<Space> rows = spaces(WorkspaceRoles.hasSpaceAction(Action.WORKSPACE_ROLE_MANAGE.code()),
                " AND w.id=?" + (withLock ? " FOR UPDATE" : ""), actor.toBytes(), workspaceId.toBytes());
        if (!rows.isEmpty() && rows.get(0).canManage()) {
            return projectId;
        }
        // 项目专属角色：项目管理员也可以管理本项目的专属角色
        if (projectId != null) {
            io.specferry.apps.server.auth.ProjectAccessGuard guard = accessGuards.getIfAvailable();
            if (guard != null) {
                guard.authorize(projectId, actor, Action.MEMBER_MANAGE);
                return projectId;
            }
        }
        throw new AccessDeniedException("需要「管理空间角色」权限");
    }

    private RoleView requireRole(ObjectId workspaceId, ObjectId roleId) {
        RoleView role = getRole(workspaceId, roleId);
        return role;
    }

    private static String roleKind(RoleInput input) {
        String kind = input.kind() == null || input.kind().isBlank() ? "" : input.kind().trim();
        if (!"SPACE".equals(kind) && !"PROJECT".equals(kind)) {
            throw new ChangeValidationException("kind", "kind 只能是 SPACE 或 PROJECT");
        }
        return kind;
    }

    private static String displayName(RoleInput input) {
        String name = input.displayName() == null ? "" : input.displayName().trim();
        if (name.isEmpty() || name.length() > 64) {
            throw new ChangeValidationException("displayName", "角色名称须为 1–64 个字符");
        }
        return name;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** 权限码清单校验：角色只能从本层权限里选（docs/24 §2）。 */
    private void insertRoleActions(ObjectId roleId, String kind, List<String> actions) {
        if (actions == null || actions.isEmpty()) {
            return;
        }
        Action.Tier expected = "SPACE".equals(kind) ? Action.Tier.SPACE : Action.Tier.PROJECT;
        List<Action> parsed = actions.stream().map(code -> {
            Action action = Action.fromCode(code);
            if (action.tier() != expected) {
                throw new ChangeValidationException("actions", "角色只能从本层权限里选");
            }
            return action;
        }).toList();
        db().batchUpdate("INSERT INTO role_action(role_id,action) VALUES (?,?)",
                parsed, parsed.size(), (ps, action) -> {
                    ps.setBytes(1, roleId.toBytes());
                    ps.setString(2, action.code());
                });
    }

    private void auditRole(ObjectId workspaceId, ObjectId actor, String kind, String action, String reason) {
        ManagementAudit.record(audit, workspaceId, null, actor, switch (kind) {
                    case "SPACE" -> "workspace." + action;
                    default -> "project." + action;
                }, "role", workspaceId, reason);
    }

    private static List<String> toCodeList(String commaSeparated) {
        if (commaSeparated == null || commaSeparated.isBlank()) {
            return List.of();
        }
        return List.of(commaSeparated.split(","));
    }
}
