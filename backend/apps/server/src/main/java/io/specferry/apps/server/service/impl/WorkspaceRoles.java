package io.specferry.apps.server.service.impl;

import io.specferry.apps.server.auth.BootstrapServiceImpl;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Action;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/**
 * 内置角色与空间权限判定（docs/24 §4.2 第二批）。
 *
 * <p>内置角色按 {@code role.kind} 创建：{@code admin}/{@code developer} 是 PROJECT 角色（项目权限），
 * {@code space_admin} 是 SPACE 角色（4 项空间权限）。「空间管理员」不再按角色名叫 admin 判定，
 * 改按空间权限码判定：{@link #hasSpaceAction(String)} 生成「成员在该空间持有某空间权限」的 SQL 片段。
 * 兼容旧空间缺少内置角色的情况：{@link #ensure} 在调用方持有空间行锁的事务里按需创建。
 */
final class WorkspaceRoles {

    /** 内置角色码。 */
    static final String ROLE_SPACE_ADMIN = "space_admin";

    /** 内置角色的中文名（docs/24：界面只显示中文名）。 */
    static final String LABEL_ADMIN = "项目管理员";
    static final String LABEL_DEVELOPER = "开发者";
    static final String LABEL_SPACE_ADMIN = "空间管理员";

    private WorkspaceRoles() {}

    /** 判定当前用户在某个空间是否持有某项空间权限；空间成员表以 wm、空间表以 w 别名出现。 */
    static String hasSpaceAction(String action) {
        return "EXISTS (SELECT 1 FROM role_binding b JOIN role r ON r.id=b.role_id AND r.workspace_id=w.id"
                + " JOIN role_action ra ON ra.role_id=r.id AND ra.action='" + action + "'"
                + " WHERE b.workspace_id=w.id AND b.subject_type='user' AND b.subject_id=wm.user_id"
                + " AND b.scope_type='workspace' AND b.scope_id=w.id"
                + " AND (b.expires_at IS NULL OR b.expires_at>UTC_TIMESTAMP(6)))";
    }

    /** 任意空间管理权限（四个空间权限任一），供列表里的 canManage 标志。 */
    static final String MANAGE_ANY = "("
            + hasSpaceAction(Action.WORKSPACE_MEMBER_MANAGE.code()) + " OR "
            + hasSpaceAction(Action.WORKSPACE_ROLE_MANAGE.code()) + " OR "
            + hasSpaceAction(Action.WORKSPACE_UPDATE.code()) + " OR "
            + hasSpaceAction(Action.PROJECT_CREATE.code()) + ")";

    static void grant(JdbcTemplate db, ObjectId workspace, ObjectId user, ObjectId project, String code) {
        byte[] w = workspace.toBytes();
        byte[] role = ensure(db, workspace, code);
        db.update("INSERT INTO role_binding(workspace_id,subject_type,subject_id,scope_type,scope_id,role_id)"
                        + " VALUES (?,'user',?,?,?,?)", w, user.toBytes(), project == null ? "workspace" : "project",
                project == null ? w : project.toBytes(), role);
    }

    /** 查询空间内同码内置角色，不存在时创建；返回角色 ID。角色只从本层权限里选。 */
    static byte[] ensure(JdbcTemplate db, ObjectId workspace, String code) {
        byte[] w = workspace.toBytes();
        List<byte[]> roles = db.query("SELECT id FROM role WHERE workspace_id=? AND code=? AND builtin=TRUE",
                (rs, i) -> rs.getBytes(1), w, code);
        byte[] role;
        if (roles.isEmpty()) {
            Action[] actions = actionsOf(code);
            role = ObjectId.newId().toBytes();
            db.update("INSERT INTO role(workspace_id,id,code,builtin,kind,display_name) VALUES (?,?,?,TRUE,?,?)",
                    w, role, code, kindOf(code), labelOf(code));
            db.batchUpdate("INSERT INTO role_action(role_id,action) VALUES (?,?)",
                    java.util.Arrays.asList(actions), actions.length,
                    (ps, action) -> {
                        ps.setBytes(1, role);
                        ps.setString(2, action.code());
                    });
        } else {
            role = roles.get(0);
        }
        return role;
    }

    private static Action[] actionsOf(String code) {
        // 内置角色只拿本层权限：admin/developer 是 PROJECT 角色，space_admin 是 SPACE 角色
        return switch (code) {
            case "admin" -> Action.ofTier(Action.Tier.PROJECT);
            case "developer" -> BootstrapServiceImpl.DEVELOPER_ACTIONS.toArray(Action[]::new);
            case ROLE_SPACE_ADMIN -> Action.ofTier(Action.Tier.SPACE);
            default -> throw new IllegalArgumentException("无效角色");
        };
    }

    private static String kindOf(String code) {
        return ROLE_SPACE_ADMIN.equals(code) ? "SPACE" : "PROJECT";
    }

    private static String labelOf(String code) {
        return switch (code) {
            case "admin" -> LABEL_ADMIN;
            case "developer" -> LABEL_DEVELOPER;
            case ROLE_SPACE_ADMIN -> LABEL_SPACE_ADMIN;
            default -> throw new IllegalArgumentException("无效角色");
        };
    }
}
