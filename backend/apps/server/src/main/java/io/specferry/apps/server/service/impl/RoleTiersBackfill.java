package io.specferry.apps.server.service.impl;

import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Action;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 三层角色拆分的存量回填（docs/24 §4.1 第二批，V15 只加列、回填放启动）。可重复执行：
 *
 * <ol>
 *   <li>补齐内置角色的中文名（界面只显示中文名）；</li>
 *   <li>每个空间补一个内置「空间管理员」（kind = SPACE，4 项空间权限；ID 用 UUID v4）；</li>
 *   <li>现在挂着空间级内置 admin 绑定的人就是空间管理员，给他们补一条 space_admin 绑定。
 *   原来的 admin、developer 绑定不动，成为「继承的项目角色」，升级后每个人的项目权限和升级前完全一样。</li>
 * </ol>
 */
@Component
public class RoleTiersBackfill implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(RoleTiersBackfill.class);

    private final ObjectProvider<JdbcTemplate> database;

    public RoleTiersBackfill(ObjectProvider<JdbcTemplate> database) {
        this.database = database;
    }

    @Override
    public void run(ApplicationArguments args) {
        JdbcTemplate db = database.getIfAvailable();
        if (db == null) {
            return;
        }
        try {
            backfill(db);
        } catch (Exception e) {
            // 回填失败不阻断启动：幂等，下次启动重试
            log.warn("三层角色回填未完成（下次启动重试）：{}", e.getMessage());
        }
    }

    private void backfill(JdbcTemplate db) {
        // a. 内置角色中文名
        db.update("UPDATE role SET display_name = ? WHERE code = ? AND builtin = TRUE"
                + " AND (display_name IS NULL OR display_name = '')",
                WorkspaceRoles.LABEL_ADMIN, AuthSchema.ROLE_ADMIN);
        db.update("UPDATE role SET display_name = ? WHERE code = ? AND builtin = TRUE"
                + " AND (display_name IS NULL OR display_name = '')",
                WorkspaceRoles.LABEL_DEVELOPER, AuthSchema.ROLE_DEVELOPER);
        // b. 每个空间补内置空间管理员（kind = SPACE）
        List<byte[]> workspaces = db.queryForList("SELECT id FROM workspace", byte[].class);
        for (byte[] w : workspaces) {
            WorkspaceRoles.ensure(db, ObjectId.fromBytes(w), WorkspaceRoles.ROLE_SPACE_ADMIN);
        }
        // c. 存量空间管理员：workspace 作用域的内置 admin 绑定 → 补一条 space_admin 绑定
        int granted = db.update("""
                INSERT INTO role_binding(workspace_id, subject_type, subject_id, scope_type, scope_id, role_id)
                SELECT rb.workspace_id, 'user', rb.subject_id, 'workspace', rb.workspace_id, r2.id
                FROM role_binding rb
                  JOIN role r ON r.id = rb.role_id AND r.workspace_id = rb.workspace_id
                  JOIN role r2 ON r2.workspace_id = rb.workspace_id AND r2.code = ? AND r2.builtin = TRUE
                WHERE rb.subject_type = 'user' AND rb.scope_type = 'workspace' AND rb.scope_id = rb.workspace_id
                  AND r.code = ? AND r.builtin = TRUE
                ON DUPLICATE KEY UPDATE role_id = VALUES(role_id)
                """, WorkspaceRoles.ROLE_SPACE_ADMIN, AuthSchema.ROLE_ADMIN);
        if (granted > 0) {
            log.info("已为 {} 个存量空间管理员补上空间管理员角色", granted);
        }
        // d. 存量第三方账号补「本地占名行」（docs/25：password_hash 留空，本地登录仍被拒绝；
        //    提交主体解析、按登录名添加成员、重置密码等管理动作需要能按本地身份找到人）
        int healed = db.update("""
                INSERT INTO identity(user_id, issuer, subject, password_hash)
                SELECT i.user_id, 'specferry:local', i.subject, NULL
                FROM identity i
                JOIN user_account u ON u.id = i.user_id
                WHERE i.issuer LIKE 'provider:%'
                  AND NOT EXISTS (SELECT 1 FROM identity x
                        WHERE x.user_id = i.user_id AND x.issuer = 'specferry:local')
                  AND NOT EXISTS (SELECT 1 FROM identity y
                        WHERE y.issuer = 'specferry:local' AND y.subject = i.subject)
                """);
        if (healed > 0) {
            log.info("已为 {} 个存量第三方账号补上本地占名身份", healed);
        }
    }
}
