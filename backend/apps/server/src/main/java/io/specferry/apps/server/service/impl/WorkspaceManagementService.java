package io.specferry.apps.server.service.impl;

import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.apps.server.auth.AuthSessionRegistry;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.WorkspaceConflictException;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.AuditSink;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;

@Service
public class WorkspaceManagementService {
    public record Space(String workspaceId, String slug, String displayName, String state, boolean canManage) {}
    public record Project(String projectId, String workspaceId, String slug, String displayName, String state,
                          boolean canManage, boolean canRead) {}
    public record Member(String userId, String username, String displayName, String role) {}

    // 项目级管理员没有空间管理权。过期、停用及已删除空间均不参与管理目录。
    private static final String SPACES = """
            SELECT w.id, w.slug, COALESCE(w.display_name, w.slug) label, w.state,
              %s AS manager
            FROM workspace w JOIN workspace_member wm ON wm.workspace_id=w.id
            WHERE wm.user_id=? AND wm.state='ACTIVE' AND w.state IN ('ACTIVE','ARCHIVED')
            """.formatted(WorkspaceRoles.IS_ADMIN);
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
    private static final String MEMBERS = """
            SELECT m.user_id, u.display_name, i.subject,
                   GROUP_CONCAT(DISTINCT r.code ORDER BY r.code) roles
            FROM workspace_member m JOIN user_account u ON m.user_id=u.id
            LEFT JOIN identity i ON i.user_id=u.id AND i.issuer=?
            LEFT JOIN role_binding b ON b.workspace_id=m.workspace_id AND b.subject_type='user' AND b.subject_id=u.id
              AND b.scope_type='workspace' AND b.scope_id=m.workspace_id
              AND (b.expires_at IS NULL OR b.expires_at>UTC_TIMESTAMP(6))
            LEFT JOIN role r ON r.id=b.role_id AND r.workspace_id=m.workspace_id
            WHERE m.workspace_id=? AND m.state='ACTIVE'
            GROUP BY m.user_id, u.display_name, i.subject ORDER BY u.display_name
            """;
    private final ObjectProvider<JdbcTemplate> database;
    private final ObjectProvider<UserDirectory> users;
    private final ObjectProvider<AuditSink> audit;
    private final ObjectProvider<AuthSessionRegistry> sessions;

    public WorkspaceManagementService(ObjectProvider<JdbcTemplate> database, ObjectProvider<UserDirectory> users,
                                      ObjectProvider<AuditSink> audit, ObjectProvider<AuthSessionRegistry> sessions) {
        this.sessions = sessions;
        this.database = database;
        this.users = users;
        this.audit = audit;
    }

    private JdbcTemplate db() { return database.getObject(); }
    private ObjectId actor(String name) { return users.getObject().requireByUsername(name).userId(); }

    private static ObjectId parse(String id) {
        try {
            return ObjectId.of(id);
        } catch (IllegalArgumentException e) {
            throw new ChangeValidationException("id", "无效的 ID");
        }
    }

    private List<Space> spaces(String suffix, Object... args) {
        return db().query(SPACES + suffix, (rs, i) -> new Space(ObjectId.fromBytes(rs.getBytes("id")).value(),
                rs.getString("slug"), rs.getString("label"), rs.getString("state"), rs.getBoolean("manager")), args);
    }

    public List<Space> list(String name) {
        return spaces(" HAVING w.state='ACTIVE' OR manager ORDER BY w.state, w.slug='default' DESC, w.slug",
                actor(name).toBytes());
    }

    private Space require(ObjectId actor, ObjectId id, boolean admin, boolean lock) {
        List<Space> rows = spaces(" AND w.id=?" + (lock ? " FOR UPDATE" : ""), actor.toBytes(), id.toBytes());
        if (rows.isEmpty() || (admin && !rows.get(0).canManage())) throw new AccessDeniedException("无空间管理权限");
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
        if (spaces(" AND w.state='ACTIVE' AND " + WorkspaceRoles.IS_ADMIN + " LIMIT 1 FOR UPDATE",
                actor.toBytes()).isEmpty()) {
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
        addMember(id, actor, "admin");
        log(id, actor, "create", null);
        return new Space(id.value(), slug, displayName, "ACTIVE", true);
    }

    @Transactional
    public Space edit(String name, String key, String displayName, String slug) {
        ObjectId actor = actor(name), id = parse(key);
        Space space = require(actor, id, true, true);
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
        Space space = require(actor, id, true, true);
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
        active(require(actor, id, false, false));
        return db().query(PROJECTS,(rs, i) -> new Project(ObjectId.fromBytes(rs.getBytes("id")).value(), key,
                rs.getString("slug"), rs.getString("label"), rs.getString("state"), rs.getBoolean("manager"),
                rs.getBoolean("readable")), actor.toBytes(), actor.toBytes(), id.toBytes());
    }

    public List<Member> members(String name, String key) {
        ObjectId id = parse(key);
        active(require(actor(name), id, true, false));
        return db().query(MEMBERS,(rs, i) -> new Member(ObjectId.fromBytes(rs.getBytes("user_id")).value(),
                rs.getString("subject"), rs.getString("display_name"), rs.getString("roles")), AuthSchema.ISSUER_LOCAL, id.toBytes());
    }

    private void addMember(ObjectId id, ObjectId user, String role) {
        db().update("INSERT INTO workspace_member(workspace_id, user_id, state, joined_at) VALUES (?,?,'ACTIVE', UTC_TIMESTAMP(6))"
                + " ON DUPLICATE KEY UPDATE state='ACTIVE', joined_at=UTC_TIMESTAMP(6)", id.toBytes(), user.toBytes());
        WorkspaceRoles.grant(db(), id, user, null, role);
    }

    @Transactional
    public void add(String name, String key, String username, String role) {
        ObjectId actor = actor(name), id = parse(key);
        active(require(actor, id, true, true));
        List<byte[]> ids = db().query("SELECT u.id FROM user_account u JOIN identity i ON i.user_id=u.id"
                + " WHERE i.issuer=? AND i.subject=? AND u.state='ACTIVE'",(rs, i) -> rs.getBytes(1), AuthSchema.ISSUER_LOCAL, username);
        if (ids.isEmpty()) throw new ChangeValidationException("username", "未找到可用的平台账号");
        ObjectId user = ObjectId.fromBytes(ids.get(0));
        if (isMember(id, user)) throw new WorkspaceConflictException("该账号已加入空间，请直接修改角色");
        addMember(id, user, role);
        log(id, actor, "member_add", user);
    }

    private boolean isMember(ObjectId id, ObjectId user) {
        return !db().queryForList("SELECT user_id FROM workspace_member WHERE workspace_id=? AND user_id=?"
                + " AND state='ACTIVE' FOR UPDATE", id.toBytes(), user.toBytes()).isEmpty();
    }

    @Transactional
    public void change(String name, String key, String target, String role) {
        ObjectId actor = actor(name), id = parse(key), user = parse(target);
        active(require(actor, id, true, true));
        if (user.equals(actor)) throw new WorkspaceConflictException("不能移除自己或修改自己的角色");
        if (!isMember(id, user)) throw new WorkspaceConflictException("成员已移除，请刷新");
        db().update("DELETE FROM role_binding WHERE workspace_id=? AND subject_type='user' AND subject_id=?"
                + (role == null ? "" : " AND scope_type='workspace' AND scope_id=workspace_id"), id.toBytes(), user.toBytes());
        if (role == null) {
            db().update("UPDATE workspace_member SET state='DISABLED' WHERE workspace_id=? AND user_id=?",
                    id.toBytes(), user.toBytes());
        } else {
            WorkspaceRoles.grant(db(), id, user, null, role);
        }
        log(id, actor, role == null ? "member_remove" : "member_update", user);
        // 与项目成员管理一致，撤权后使旧会话失效。事务回滚时不影响原会话。
        if (role == null || "developer".equals(role)) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sessions.ifAvailable(registry -> registry.revokeUser(user));
                }
            });
        }
    }
}
