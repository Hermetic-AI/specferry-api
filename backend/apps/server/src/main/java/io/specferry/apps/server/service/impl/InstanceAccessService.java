package io.specferry.apps.server.service.impl;

import io.specferry.apps.server.auth.InstanceAdminGuard;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Action;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 三层访问概览与权限检查（docs/24 §4.3 第二批）。
 *
 * <p>口径与 {@code JdbcPolicyProvider} 一致：不是空间成员一律无权限；项目权限 = 继承（workspace 作用域
 * 的 PROJECT 角色）∪ 项目专属（project 作用域绑定）；平台管理员是管理面身份，不带来项目内容权限。
 */
@Service
public class InstanceAccessService {

    /** 单项权限：allow + 来源（角色编码、角色中文名、授予范围）。 */
    public record Item(String code, String label, String group, boolean allow, List<Source> sources) {
    }

    /** 权限来源。scope：inherit 继承自空间 / project 项目专属 / space 空间角色。 */
    public record Source(String role, String roleLabel, String scope) {
    }

    public record SpaceCheck(String note, List<Item> items) {
    }

    public record ProjectCheck(String note, List<Item> items) {
    }

    /** 账号访问概览。 */
    public record AccessView(boolean instanceAdmin, List<SpaceAccess> spaces, List<ProjectAccess> projectRoles) {
    }

    public record SpaceAccess(String workspaceId, String name, String slug, String spaceRole, String spaceRoleLabel,
            String inheritProjectRole, String inheritProjectRoleLabel) {
    }

    public record ProjectAccess(String projectId, String name, String workspaceId, String role, String roleLabel,
            String expiresAt) {
    }

    /** 权限检查结果：平台、空间、项目三块。 */
    public record CheckView(String userId, String projectId, boolean instanceAdmin,
            SpaceCheck space, ProjectCheck project) {
    }

    /** 角色的 id / 编码 / 中文名。 */
    private record RoleMeta(ObjectId id, String code, String label) {
    }

    private final ObjectProvider<JdbcTemplate> database;

    private final ObjectProvider<InstanceAdminGuard> instanceAdmins;

    public InstanceAccessService(ObjectProvider<JdbcTemplate> database, ObjectProvider<InstanceAdminGuard> instanceAdmins) {
        this.database = database;
        this.instanceAdmins = instanceAdmins;
    }

    private JdbcTemplate db() {
        return database.getObject();
    }

    /** 账号的平台角色、各空间的空间角色与继承的项目角色、各项目的专属角色。 */
    public AccessView access(ObjectId userId) {
        boolean admin = isAdmin(userId);
        Map<ObjectId, SpaceAccess> spaces = new java.util.LinkedHashMap<>();
        db().query("""
                        SELECT wm.workspace_id, COALESCE(w.display_name, w.slug) wname, w.slug, r.kind, r.code,
                          COALESCE(r.display_name, r.code) label
                        FROM workspace_member wm
                        JOIN workspace w ON w.id = wm.workspace_id AND w.state = 'ACTIVE'
                        LEFT JOIN role_binding b ON b.workspace_id = wm.workspace_id
                          AND b.subject_type = 'user' AND b.subject_id = wm.user_id
                          AND b.scope_type = 'workspace' AND b.scope_id = wm.workspace_id
                          AND (b.expires_at IS NULL OR b.expires_at > UTC_TIMESTAMP(6))
                        LEFT JOIN role r ON r.id = b.role_id
                        WHERE wm.user_id = ? AND wm.state = 'ACTIVE'
                        ORDER BY w.slug
                        """,
                (java.sql.ResultSet rs) -> {
                    ObjectId wid = ObjectId.fromBytes(rs.getBytes("workspace_id"));
                    SpaceAccess current = spaces.get(wid);
                    SpaceAccess access = current != null ? current : new SpaceAccess(wid.value(),
                            rs.getString("wname"), rs.getString("slug"), null, null, null, null);
                    String kind = rs.getString("kind");
                    if (kind == null) {
                        spaces.putIfAbsent(wid, access);
                        return;
                    }
                    if ("SPACE".equals(kind)) {
                        spaces.put(wid, new SpaceAccess(wid.value(), access.name(), access.slug(),
                                rs.getString("code"), rs.getString("label"),
                                access.inheritProjectRole(), access.inheritProjectRoleLabel()));
                    } else {
                        spaces.put(wid, new SpaceAccess(wid.value(), access.name(), access.slug(),
                                access.spaceRole(), access.spaceRoleLabel(), rs.getString("code"), rs.getString("label")));
                    }
                }, userId.toBytes());
        List<ProjectAccess> projectRoles = db().query("""
                        SELECT b.scope_id, COALESCE(p.display_name, p.slug) pname, p.workspace_id, r.code,
                          COALESCE(r.display_name, r.code) label, b.expires_at
                        FROM role_binding b
                        JOIN project p ON p.id = b.scope_id AND p.workspace_id = b.workspace_id
                        JOIN role r ON r.id = b.role_id AND r.workspace_id = b.workspace_id
                        WHERE b.subject_type = 'user' AND b.subject_id = ? AND b.scope_type = 'project'
                          AND (b.expires_at IS NULL OR b.expires_at > UTC_TIMESTAMP(6))
                        ORDER BY p.slug
                        """,
                (rs, i) -> new ProjectAccess(ObjectId.fromBytes(rs.getBytes("scope_id")).value(),
                        rs.getString("pname"),
                        ObjectId.fromBytes(rs.getBytes("workspace_id")).value(),
                        rs.getString("code"), rs.getString("label"),
                        expiresAt(rs.getObject("expires_at", LocalDateTime.class))),
                userId.toBytes());
        return new AccessView(admin, List.copyOf(spaces.values()), projectRoles);
    }

    /** 权限检查：返回这个人在所属空间的空间权限、在这个项目的项目权限，以及每项的来源。 */
    public CheckView check(ObjectId userId, ObjectId projectId) {
        boolean admin = isAdmin(userId);
        List<byte[]> workspaces = db().query("SELECT workspace_id FROM project WHERE id = ?",
                (rs, i) -> rs.getBytes("workspace_id"), projectId.toBytes());
        if (workspaces.isEmpty()) {
            throw new IllegalArgumentException("项目不存在");
        }
        ObjectId workspaceId = ObjectId.fromBytes(workspaces.get(0));
        Long member = db().queryForObject(
                "SELECT COUNT(*) FROM workspace_member WHERE workspace_id = ? AND user_id = ? AND state = 'ACTIVE'",
                Long.class, workspaceId.toBytes(), userId.toBytes());
        if (member == null || member == 0) {
            String note = "不是该空间的有效成员。只有先成为空间成员，项目角色才会生效。";
            return new CheckView(userId.value(), projectId.value(), admin,
                    new SpaceCheck(note, List.of()), new ProjectCheck(note, List.of()));
        }
        // 空间角色与继承的项目角色（workspace 作用域），项目专属角色（project 作用域）
        RoleMeta spaceRole = singleRole(workspaceId, userId, "SPACE");
        RoleMeta inheritRole = singleRole(workspaceId, userId, "PROJECT");
        List<RoleMeta> projectRoles = db().query("""
                        SELECT r.id, r.code, COALESCE(r.display_name, r.code) label
                        FROM role_binding b JOIN role r ON r.id = b.role_id AND r.workspace_id = b.workspace_id
                        WHERE b.workspace_id = ? AND b.subject_type = 'user' AND b.subject_id = ?
                          AND b.scope_type = 'project' AND b.scope_id = ?
                          AND (b.expires_at IS NULL OR b.expires_at > UTC_TIMESTAMP(6))
                        ORDER BY r.code
                        """,
                (rs, i) -> new RoleMeta(ObjectId.fromBytes(rs.getBytes("id")),
                        rs.getString("code"), rs.getString("label")),
                workspaceId.toBytes(), userId.toBytes(), projectId.toBytes());
        // 空间权限：来自空间角色
        List<Item> spaceItems = new ArrayList<>();
        for (Action action : Action.ofTier(Action.Tier.SPACE)) {
            boolean allow = spaceRole != null && roleHas(spaceRole.id(), action.code());
            spaceItems.add(new Item(action.code(), action.label(), action.group(), allow,
                    allow ? List.of(new Source(spaceRole.code(), spaceRole.label(), "space")) : List.of()));
        }
        String spaceNote = spaceRole == null ? "没有空间角色，只有空间成员身份。" : "";
        // 项目权限 = 继承 ∪ 项目专属（docs/24 §2：并集，不收窄）
        List<Item> projectItems = new ArrayList<>();
        for (Action action : Action.ofTier(Action.Tier.PROJECT)) {
            List<Source> sources = new ArrayList<>();
            if (inheritRole != null && roleHas(inheritRole.id(), action.code())) {
                sources.add(new Source(inheritRole.code(), inheritRole.label(), "inherit"));
            }
            for (RoleMeta role : projectRoles) {
                if (roleHas(role.id(), action.code())) {
                    sources.add(new Source(role.code(), role.label(), "project"));
                }
            }
            projectItems.add(new Item(action.code(), action.label(), action.group(), !sources.isEmpty(), sources));
        }
        String projectNote = inheritRole == null && projectRoles.isEmpty()
                ? "没有项目角色：既没有从空间继承，也没有项目专属角色。" : "";
        return new CheckView(userId.value(), projectId.value(), admin,
                new SpaceCheck(spaceNote, spaceItems), new ProjectCheck(projectNote, projectItems));
    }

    private boolean isAdmin(ObjectId userId) {
        InstanceAdminGuard guard = instanceAdmins.getIfAvailable();
        return guard != null && guard.isAdmin(userId);
    }

    /** 用户在空间里的单条某层角色（workspace 作用域绑定）。 */
    private RoleMeta singleRole(ObjectId workspaceId, ObjectId userId, String kind) {
        List<RoleMeta> rows = db().query("""
                        SELECT r.id, r.code, COALESCE(r.display_name, r.code) label
                        FROM role_binding b JOIN role r ON r.id = b.role_id AND r.workspace_id = b.workspace_id
                        WHERE b.workspace_id = ? AND b.subject_type = 'user' AND b.subject_id = ?
                          AND b.scope_type = 'workspace' AND b.scope_id = b.workspace_id AND r.kind = ?
                          AND (b.expires_at IS NULL OR b.expires_at > UTC_TIMESTAMP(6))
                        ORDER BY r.code LIMIT 1
                        """,
                (rs, i) -> new RoleMeta(ObjectId.fromBytes(rs.getBytes("id")),
                        rs.getString("code"), rs.getString("label")),
                workspaceId.toBytes(), userId.toBytes(), kind);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private boolean roleHas(ObjectId roleId, String action) {
        Long count = db().queryForObject("SELECT COUNT(*) FROM role_action WHERE role_id = ? AND action = ?",
                Long.class, roleId.toBytes(), action);
        return count != null && count > 0;
    }

    private static String expiresAt(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC).toString();
    }
}
