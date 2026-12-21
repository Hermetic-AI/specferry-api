package io.specferry.apps.server.service.impl;

import io.specferry.apps.server.auth.BootstrapServiceImpl;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Action;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/** 在调用方持有空间行锁的事务中初始化内置角色，兼容旧空间缺少 developer 的情况。 */
final class WorkspaceRoles {
    // 目录和写入共用同一判定。外层查询以 w、wm 表示空间和有效成员。
    static final String IS_ADMIN = """
            EXISTS (SELECT 1 FROM role_binding b JOIN role r ON r.id=b.role_id AND r.workspace_id=w.id
                      WHERE b.workspace_id=w.id AND b.subject_type='user' AND b.subject_id=wm.user_id
                        AND b.scope_type='workspace' AND b.scope_id=w.id AND r.code='admin' AND r.builtin=TRUE
                        AND (b.expires_at IS NULL OR b.expires_at>UTC_TIMESTAMP(6)))
            """;

    private WorkspaceRoles() {}

    static void grant(JdbcTemplate db, ObjectId workspace, ObjectId user, ObjectId project, String code) {
        byte[] w = workspace.toBytes();
        byte[] role = ensure(db, workspace, code);
        db.update("INSERT INTO role_binding(workspace_id,subject_type,subject_id,scope_type,scope_id,role_id)"
                        + " VALUES (?,'user',?,?,?,?)", w, user.toBytes(), project == null ? "workspace" : "project",
                project == null ? w : project.toBytes(), role);
    }

    static byte[] ensure(JdbcTemplate db, ObjectId workspace, String code) {
        if (!"developer".equals(code) && !"admin".equals(code)) throw new IllegalArgumentException("无效角色");
        byte[] w = workspace.toBytes();
        List<byte[]> roles = db.query("SELECT id FROM role WHERE workspace_id=? AND code=? AND builtin=TRUE",
                (rs, i) -> rs.getBytes(1), w, code);
        byte[] role;
        if (roles.isEmpty()) {
            role = ObjectId.newId().toBytes();
            db.update("INSERT INTO role(workspace_id,id,code,builtin) VALUES (?,?,?,TRUE)", w, role, code);
            List<Action> actions = "admin".equals(code) ? List.of(Action.values()) : BootstrapServiceImpl.DEVELOPER_ACTIONS;
            db.batchUpdate("INSERT INTO role_action(role_id,action) VALUES (?,?)", actions, actions.size(),
                    (ps, action) -> {
                        ps.setBytes(1, role);
                        ps.setString(2, action.code());
                    });
        } else {
            role = roles.get(0);
        }
        return role;
    }
}
