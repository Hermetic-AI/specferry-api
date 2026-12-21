package io.specferry.apps.server.service.impl;

import io.specferry.apps.server.auth.AuthAuditRecorder;
import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.apps.server.auth.InstanceAdminGuard;
import io.specferry.apps.server.auth.PasswordService;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.InstanceUserNotFoundException;
import io.specferry.apps.server.service.InstanceUserManagementService;
import io.specferry.apps.server.service.LastAdminProtectedException;
import io.specferry.apps.server.service.WorkspaceConflictException;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Effect;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@link InstanceUserManagementService} 的 JDBC 实现（docs/24 §4.4）。新建账号、重置密码的写入
 * 逻辑与 {@code BootstrapServiceImpl} 保持同一形态（Argon2id 摘要、{@code must_change_password}
 * 置位）。平台管理员保护：对自己授予/取消平台管理员或停用自己一律拒绝（409）；取消或停用会使
 * 平台失去最后一个「启用」平台管理员时拒绝（409），行锁让并发撤销串行化。
 */
public class InstanceUserManagementServiceImpl implements InstanceUserManagementService {

    private static final String USERNAME_PATTERN = "[a-zA-Z0-9_.-]{1,48}";

    private final JdbcTemplate jdbcTemplate;

    private final org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;

    private final AuthAuditRecorder auditRecorder;

    private final io.specferry.apps.server.auth.AuthSessionRegistry sessions;

    private final InstanceAdminGuard guard;

    private final int minPasswordLength;

    public InstanceUserManagementServiceImpl(JdbcTemplate jdbcTemplate,
            org.springframework.security.crypto.password.PasswordEncoder passwordEncoder,
            AuthAuditRecorder auditRecorder, io.specferry.apps.server.auth.AuthSessionRegistry sessions,
            InstanceAdminGuard guard, int minPasswordLength) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.passwordEncoder = Objects.requireNonNull(passwordEncoder, "passwordEncoder must not be null");
        this.auditRecorder = auditRecorder;
        this.sessions = sessions;
        this.guard = Objects.requireNonNull(guard, "guard must not be null");
        this.minPasswordLength = minPasswordLength;
    }

    // ---------- 查询 ----------

    @Override
    public Overview overview() {
        return jdbcTemplate.queryForObject(
                "SELECT"
                        + " (SELECT COUNT(*) FROM " + AuthSchema.TABLE_USER_ACCOUNT + ") AS users,"
                        + " (SELECT COUNT(*) FROM " + AuthSchema.TABLE_USER_ACCOUNT + " WHERE state = ?) AS active,"
                        + " (SELECT COUNT(*) FROM " + AuthSchema.TABLE_INSTANCE_ADMIN + " ia"
                        + "   JOIN " + AuthSchema.TABLE_USER_ACCOUNT + " u ON u.id = ia.user_id"
                        + "   WHERE u.state = ?) AS admins,"
                        + " (SELECT COUNT(*) FROM " + AuthSchema.TABLE_USER_ACCOUNT
                        + "   WHERE must_change_password = TRUE AND state = ?) AS must_change,"
                        + " (SELECT COUNT(*) FROM " + AuthSchema.TABLE_WORKSPACE + " WHERE state = ?) AS spaces",
                (rs, i) -> {
                    long users = rs.getLong("users");
                    long active = rs.getLong("active");
                    return new Overview(users, active, users - active, rs.getLong("admins"),
                            rs.getLong("must_change"), rs.getLong("spaces"));
                },
                AuthSchema.STATE_ACTIVE, AuthSchema.STATE_ACTIVE, AuthSchema.STATE_ACTIVE, AuthSchema.STATE_ACTIVE);
    }

    @Override
    public Page list(String query, String state, Boolean instanceAdmin, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), 100);
        int safePage = Math.max(page, 0);
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (query != null && !query.isBlank()) {
            where.append(" AND (u.display_name LIKE CONCAT('%', ?, '%')"
                    + " OR EXISTS (SELECT 1 FROM " + AuthSchema.TABLE_IDENTITY + " ix"
                    + "   WHERE ix.user_id = u.id AND ix.subject LIKE CONCAT('%', ?, '%')))");
            args.add(query.trim());
            args.add(query.trim());
        }
        if (state != null && !state.isBlank()) {
            where.append(" AND u.state = ?");
            args.add(state);
        }
        if (instanceAdmin != null) {
            where.append(instanceAdmin
                    ? " AND EXISTS (SELECT 1 FROM " + AuthSchema.TABLE_INSTANCE_ADMIN + " ia WHERE ia.user_id = u.id)"
                    : " AND NOT EXISTS (SELECT 1 FROM " + AuthSchema.TABLE_INSTANCE_ADMIN + " ia WHERE ia.user_id = u.id)");
        }
        String whereSql = where.toString();
        Long total = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + AuthSchema.TABLE_USER_ACCOUNT + " u" + whereSql, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(safeSize);
        pageArgs.add(safePage * safeSize);
        List<AdminUserView> users = jdbcTemplate.query(
                "SELECT u.id, u.display_name, u.state, u.contact_email, u.must_change_password,"
                        + " EXISTS (SELECT 1 FROM " + AuthSchema.TABLE_INSTANCE_ADMIN + " ia WHERE ia.user_id = u.id) AS admin"
                        + " FROM " + AuthSchema.TABLE_USER_ACCOUNT + " u" + whereSql
                        + " ORDER BY u.created_at DESC, u.display_name LIMIT ? OFFSET ?",
                (rs, i) -> new AdminUserView(ObjectId.fromBytes(rs.getBytes("id")).value(),
                        null, rs.getString("display_name"), rs.getString("state"),
                        rs.getString("contact_email"), rs.getBoolean("admin"),
                        rs.getBoolean("must_change_password"), null, List.of(), List.of()),
                pageArgs.toArray());
        return new Page(enrich(users), total == null ? 0 : total, safePage, safeSize);
    }

    /** 批量补齐登录名、空间角色、项目专属角色与最近登录（一次列表只发固定几条 SQL）。 */
    private List<AdminUserView> enrich(List<AdminUserView> users) {
        if (users.isEmpty()) {
            return users;
        }
        List<byte[]> ids = users.stream().map(u -> ObjectId.of(u.userId()).toBytes()).toList();
        String in = placeholders(ids.size());
        // 登录名：本地身份优先，纯第三方账号取第一个签发方下的主体。块状 lambda（返回 void）才匹配
        // RowCallbackHandler 逐行回调；表达式 lambda 会被当成只取首行的 ResultSetExtractor。
        Map<String, String> usernames = new HashMap<>();
        jdbcTemplate.query("SELECT user_id, issuer, subject FROM " + AuthSchema.TABLE_IDENTITY
                + " WHERE user_id IN (" + in + ")"
                + " ORDER BY (issuer = '" + AuthSchema.ISSUER_LOCAL + "') DESC, issuer, subject",
                (java.sql.ResultSet rs) -> {
                    String key = ObjectId.fromBytes(rs.getBytes("user_id")).value();
                    usernames.putIfAbsent(key, rs.getString("subject"));
                },
                ids.toArray());
        Map<String, List<SpaceSummary>> spaces = new HashMap<>();
        jdbcTemplate.query("SELECT wm.user_id, w.id AS wid, COALESCE(w.display_name, w.slug) AS wname, w.slug"
                + " FROM " + AuthSchema.TABLE_WORKSPACE_MEMBER + " wm"
                + " JOIN " + AuthSchema.TABLE_WORKSPACE + " w ON w.id = wm.workspace_id"
                + " WHERE wm.user_id IN (" + in + ") AND wm.state = ? ORDER BY w.slug",
                (java.sql.ResultSet rs) -> {
                    String key = ObjectId.fromBytes(rs.getBytes("user_id")).value();
                    String slug = rs.getString("slug");
                    spaces.computeIfAbsent(key, k -> new ArrayList<>()).add(new SpaceSummary(
                            ObjectId.fromBytes(rs.getBytes("wid")).value(), rs.getString("wname"), slug,
                            slug != null && slug.startsWith("personal-"), List.of()));
                }, concat(ids, AuthSchema.STATE_ACTIVE));
        Map<String, List<String>> spaceRoleCodes = new HashMap<>();
        jdbcTemplate.query("SELECT rb.subject_id AS uid, rb.workspace_id AS wid, GROUP_CONCAT(DISTINCT r.code) AS codes"
                + " FROM " + AuthSchema.TABLE_ROLE_BINDING + " rb"
                + " JOIN " + AuthSchema.TABLE_ROLE + " r ON r.id = rb.role_id AND r.workspace_id = rb.workspace_id"
                + " WHERE rb.subject_type = 'user' AND rb.scope_type = 'workspace' AND rb.scope_id = rb.workspace_id"
                + " AND rb.subject_id IN (" + in + ")"
                + " AND (rb.expires_at IS NULL OR rb.expires_at > UTC_TIMESTAMP(6))"
                + " GROUP BY rb.subject_id, rb.workspace_id",
                (java.sql.ResultSet rs) -> {
                    spaceRoleCodes.put(ObjectId.fromBytes(rs.getBytes("uid")).value()
                            + ":" + ObjectId.fromBytes(rs.getBytes("wid")).value(), toList(rs.getString("codes")));
                },
                ids.toArray());
        Map<String, List<ProjectRoleSummary>> projectRoles = new HashMap<>();
        jdbcTemplate.query("SELECT rb.subject_id AS uid, rb.workspace_id AS wid, p.id AS pid,"
                + " COALESCE(p.display_name, p.slug) AS pname, r.code"
                + " FROM " + AuthSchema.TABLE_ROLE_BINDING + " rb"
                + " JOIN " + AuthSchema.TABLE_PROJECT + " p ON p.id = rb.scope_id AND p.workspace_id = rb.workspace_id"
                + " JOIN " + AuthSchema.TABLE_ROLE + " r ON r.id = rb.role_id AND r.workspace_id = rb.workspace_id"
                + " WHERE rb.subject_type = 'user' AND rb.scope_type = 'project'"
                + " AND rb.subject_id IN (" + in + ")"
                + " AND (rb.expires_at IS NULL OR rb.expires_at > UTC_TIMESTAMP(6))"
                + " ORDER BY p.slug",
                (java.sql.ResultSet rs) -> {
                    String key = ObjectId.fromBytes(rs.getBytes("uid")).value();
                    projectRoles.computeIfAbsent(key, k -> new ArrayList<>()).add(new ProjectRoleSummary(
                            ObjectId.fromBytes(rs.getBytes("pid")).value(), rs.getString("pname"),
                            ObjectId.fromBytes(rs.getBytes("wid")).value(), rs.getString("code")));
                }, ids.toArray());
        Map<String, String> lastLogins = new HashMap<>();
        jdbcTemplate.query("SELECT actor_id, MAX(created_at) AS last_at FROM " + AuthSchema.TABLE_AUDIT_EVENT
                + " WHERE action = ? AND decision = ? AND actor_id IN (" + in + ") GROUP BY actor_id",
                (java.sql.ResultSet rs) -> {
                    lastLogins.put(ObjectId.fromBytes(rs.getBytes("actor_id")).value(), rs.getString("last_at"));
                },
                concat(java.util.List.of("auth.login", "ALLOW"), ids));
        return users.stream().map(u -> {
            List<SpaceSummary> userSpaces = spaces.getOrDefault(u.userId(), List.of()).stream()
                    .map(s -> new SpaceSummary(s.workspaceId(), s.name(), s.slug(), s.personal(),
                            spaceRoleCodes.getOrDefault(u.userId() + ":" + s.workspaceId(), List.of())))
                    .toList();
            return new AdminUserView(u.userId(),
                    usernames.get(u.userId()), u.displayName(), u.state(), u.contactEmail(),
                    u.instanceAdmin(), u.mustChangePassword(), lastLogins.get(u.userId()),
                    userSpaces, projectRoles.getOrDefault(u.userId(), List.of()));
        }).toList();
    }

    // ---------- 新建 / 修改 ----------

    @Override
    @Transactional(rollbackFor = Exception.class)
    public CreatedUser create(Create command, ObjectId actorId) {
        String username = command.username() == null ? "" : command.username().trim();
        if (!username.matches(USERNAME_PATTERN)) {
            throw new ChangeValidationException("username", "用户名限 1–48 位字母、数字、点、下划线或短横线");
        }
        Long taken = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + AuthSchema.TABLE_IDENTITY
                + " WHERE issuer = ? AND subject = ?", Long.class, AuthSchema.ISSUER_LOCAL, username);
        if (taken != null && taken > 0) {
            throw new ChangeValidationException("username", "登录名已存在");
        }
        boolean generated = command.password() == null || command.password().isBlank();
        String password = generated ? PasswordService.generateTemporaryPassword() : command.password();
        if (password.length() < minPasswordLength || password.length() > 128) {
            throw new ChangeValidationException("password", "密码长度须为 " + minPasswordLength + "–128 位");
        }
        ObjectId userId = ObjectId.newId();
        jdbcTemplate.update("INSERT INTO " + AuthSchema.TABLE_USER_ACCOUNT
                        + "(id, display_name, state, created_at, contact_email, must_change_password)"
                        + " VALUES (?, ?, ?, UTC_TIMESTAMP(6), ?, TRUE)",
                userId.toBytes(), displayName(command, username), AuthSchema.STATE_ACTIVE,
                blankToNull(command.contactEmail()));
        jdbcTemplate.update("INSERT INTO " + AuthSchema.TABLE_IDENTITY
                        + "(user_id, issuer, subject, password_hash) VALUES (?, ?, ?, ?)",
                userId.toBytes(), AuthSchema.ISSUER_LOCAL, username, passwordEncoder.encode(password));
        audit(userId, "user.create", "USER_CREATED", actorId);
        if (command.workspaceId() != null && !command.workspaceId().isBlank()) {
            joinWorkspace(ObjectId.of(command.workspaceId()), userId, command.spaceRole(), command.projectRole(),
                    actorId);
        }
        if (Boolean.TRUE.equals(command.instanceAdmin())) {
            insertInstanceAdmin(userId, actorId);
            audit(userId, "instance_admin.grant", "INSTANCE_ADMIN_GRANTED", actorId);
        }
        return new CreatedUser(get(userId), generated ? password : null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public AdminUserView update(ObjectId userId, Update command, ObjectId actorId) {
        requireUser(userId);
        if (command.displayName() != null) {
            String name = command.displayName().trim();
            if (name.isEmpty() || name.length() > 64) {
                throw new ChangeValidationException("displayName", "显示名须为 1–64 个字符");
            }
            jdbcTemplate.update("UPDATE " + AuthSchema.TABLE_USER_ACCOUNT
                    + " SET display_name = ? WHERE id = ?", name, userId.toBytes());
        }
        if (command.contactEmail() != null) {
            String email = command.contactEmail().trim();
            if (email.length() > 254) {
                throw new ChangeValidationException("contactEmail", "邮箱地址过长");
            }
            jdbcTemplate.update("UPDATE " + AuthSchema.TABLE_USER_ACCOUNT
                    + " SET contact_email = ? WHERE id = ?", email.isEmpty() ? null : email, userId.toBytes());
        }
        audit(userId, "user.update", "USER_UPDATED", actorId);
        return get(userId);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void changeState(ObjectId userId, String state, ObjectId actorId) {
        requireUser(userId);
        boolean disable = AuthSchema.STATE_DISABLED.equals(state);
        if (!disable && !AuthSchema.STATE_ACTIVE.equals(state)) {
            throw new ChangeValidationException("state", "state 只能是 ACTIVE 或 DISABLED");
        }
        if (userId.equals(actorId)) {
            throw new WorkspaceConflictException("不能停用或启用自己");
        }
        if (disable && guard.isAdmin(userId)) {
            requireNotLastActiveAdmin();
        }
        jdbcTemplate.update("UPDATE " + AuthSchema.TABLE_USER_ACCOUNT + " SET state = ? WHERE id = ?",
                disable ? AuthSchema.STATE_DISABLED : AuthSchema.STATE_ACTIVE, userId.toBytes());
        if (disable && sessions != null) {
            sessions.revokeUser(userId);
        }
        audit(userId, disable ? "user.disable" : "user.enable",
                disable ? "USER_DISABLED" : "USER_ENABLED", actorId);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public String resetPassword(ObjectId userId, ObjectId actorId) {
        requireUser(userId);
        List<String> subjects = jdbcTemplate.queryForList("SELECT subject FROM " + AuthSchema.TABLE_IDENTITY
                + " WHERE user_id = ? AND issuer = ?", String.class, userId.toBytes(), AuthSchema.ISSUER_LOCAL);
        if (subjects.isEmpty()) {
            throw new WorkspaceConflictException("该账号没有本地密码，无法重置");
        }
        String temporary = PasswordService.generateTemporaryPassword();
        jdbcTemplate.update("UPDATE " + AuthSchema.TABLE_IDENTITY + " SET password_hash = ?"
                        + " WHERE issuer = ? AND subject = ?",
                passwordEncoder.encode(temporary), AuthSchema.ISSUER_LOCAL, subjects.get(0));
        jdbcTemplate.update("UPDATE " + AuthSchema.TABLE_USER_ACCOUNT
                + " SET must_change_password = TRUE WHERE id = ?", userId.toBytes());
        if (sessions != null) {
            sessions.revokeUser(userId);
        }
        audit(userId, "user.password_reset", "PASSWORD_RESET", actorId);
        return temporary;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public long revokeSessions(ObjectId userId, ObjectId actorId) {
        requireUser(userId);
        long revoked = sessions == null ? 0 : sessions.revokeUser(userId);
        audit(userId, "user.sessions_revoke", "SESSIONS_REVOKED", actorId);
        return revoked;
    }

    // ---------- 平台管理员 ----------

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void grantInstanceAdmin(ObjectId userId, ObjectId actorId) {
        requireUser(userId);
        if (userId.equals(actorId)) {
            throw new WorkspaceConflictException("不能对自己授予平台管理员");
        }
        if (guard.isAdmin(userId)) {
            throw new WorkspaceConflictException("该账号已是平台管理员");
        }
        insertInstanceAdmin(userId, actorId);
        if (sessions != null) {
            sessions.revokeUser(userId);
        }
        audit(userId, "instance_admin.grant", "INSTANCE_ADMIN_GRANTED", actorId);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void revokeInstanceAdmin(ObjectId userId, ObjectId actorId) {
        requireUser(userId);
        if (userId.equals(actorId)) {
            throw new WorkspaceConflictException("不能取消自己的平台管理员");
        }
        if (!guard.isAdmin(userId)) {
            throw new WorkspaceConflictException("该账号不是平台管理员");
        }
        requireNotLastActiveAdmin();
        jdbcTemplate.update("DELETE FROM " + AuthSchema.TABLE_INSTANCE_ADMIN + " WHERE user_id = ?",
                userId.toBytes());
        if (sessions != null) {
            sessions.revokeUser(userId);
        }
        audit(userId, "instance_admin.revoke", "INSTANCE_ADMIN_REVOKED", actorId);
    }

    /** 取详情（含摘要）。列表实现之外仅供新建后回显。 */
    private AdminUserView get(ObjectId userId) {
        List<AdminUserView> rows = jdbcTemplate.query(
                "SELECT u.id, u.display_name, u.state, u.contact_email, u.must_change_password,"
                        + " EXISTS (SELECT 1 FROM " + AuthSchema.TABLE_INSTANCE_ADMIN + " ia WHERE ia.user_id = u.id) AS admin"
                        + " FROM " + AuthSchema.TABLE_USER_ACCOUNT + " u WHERE u.id = ?",
                (rs, i) -> new AdminUserView(ObjectId.fromBytes(rs.getBytes("id")).value(), null,
                        rs.getString("display_name"), rs.getString("state"), rs.getString("contact_email"),
                        rs.getBoolean("admin"), rs.getBoolean("must_change_password"), null, List.of(), List.of()),
                userId.toBytes());
        if (rows.isEmpty()) {
            throw new InstanceUserNotFoundException("账号不存在");
        }
        return enrich(rows).get(0);
    }

    private void requireNotLastActiveAdmin() {
        List<byte[]> active = jdbcTemplate.queryForList(
                "SELECT ia.user_id FROM " + AuthSchema.TABLE_INSTANCE_ADMIN + " ia"
                        + " JOIN " + AuthSchema.TABLE_USER_ACCOUNT + " u ON u.id = ia.user_id"
                        + " WHERE u.state = ? FOR UPDATE", byte[].class, AuthSchema.STATE_ACTIVE);
        if (active.size() <= 1) {
            throw new LastAdminProtectedException("至少保留一个启用的平台管理员");
        }
    }

    private void requireUser(ObjectId userId) {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + AuthSchema.TABLE_USER_ACCOUNT
                + " WHERE id = ?", Long.class, userId.toBytes());
        if (count == null || count == 0) {
            throw new InstanceUserNotFoundException("账号不存在");
        }
    }

    private void insertInstanceAdmin(ObjectId userId, ObjectId actorId) {
        jdbcTemplate.update("INSERT INTO " + AuthSchema.TABLE_INSTANCE_ADMIN
                + "(user_id, granted_by, granted_at) VALUES (?, ?, UTC_TIMESTAMP(6))",
                userId.toBytes(), actorId.toBytes());
    }

    /** 把账号加入空间并按两字段授予角色（docs/24 §4.4；加入后可在「空间与成员」里调整）。 */
    private void joinWorkspace(ObjectId workspaceId, ObjectId userId, String spaceRole, String projectRole,
            ObjectId actorId) {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + AuthSchema.TABLE_WORKSPACE
                + " WHERE id = ? AND state = ?", Long.class, workspaceId.toBytes(), AuthSchema.STATE_ACTIVE);
        if (count == null || count == 0) {
            throw new ChangeValidationException("workspaceId", "空间不存在或未启用");
        }
        jdbcTemplate.update("INSERT INTO " + AuthSchema.TABLE_WORKSPACE_MEMBER
                        + "(workspace_id, user_id, state, joined_at) VALUES (?, ?, ?, UTC_TIMESTAMP(6))"
                        + " ON DUPLICATE KEY UPDATE state = 'ACTIVE'",
                workspaceId.toBytes(), userId.toBytes(), AuthSchema.STATE_ACTIVE);
        String space = spaceRole == null || spaceRole.isBlank() ? null : spaceRole.trim();
        String project = projectRole == null || projectRole.isBlank() ? null : projectRole.trim();
        // 缺省给「空间成员」语义：不写 SPACE 绑定即可；给了就按 kind 校验后写绑定
        if (space != null) {
            grantScopedRole(workspaceId, userId, "SPACE", space);
        }
        if (project != null) {
            grantScopedRole(workspaceId, userId, "PROJECT", project);
        }
        auditRecorder.record(workspaceId, "workspace.member_add", Effect.ALLOW, "WORKSPACE_MEMBER_ADD",
                actorId, "member", userId);
    }

    /** 按 code 写一条 workspace 作用域绑定；code 可以是内置角色或本空间的自定义角色，kind 必须匹配。 */
    private void grantScopedRole(ObjectId workspaceId, ObjectId userId, String kind, String code) {
        List<byte[]> roles = jdbcTemplate.query("SELECT id FROM role WHERE workspace_id = ? AND code = ? AND kind = ?",
                (rs, i) -> rs.getBytes(1), workspaceId.toBytes(), code, kind);
        if (roles.isEmpty()) {
            throw new ChangeValidationException("spaceRole", "角色不存在或不属于这一层");
        }
        jdbcTemplate.update("INSERT INTO role_binding(workspace_id, subject_type, subject_id, scope_type, scope_id, role_id)"
                        + " VALUES (?, 'user', ?, 'workspace', ?, ?) ON DUPLICATE KEY UPDATE role_id = VALUES(role_id)",
                workspaceId.toBytes(), userId.toBytes(), workspaceId.toBytes(), roles.get(0));
    }

    private void audit(ObjectId targetUserId, String action, String reason, ObjectId actorId) {
        if (auditRecorder != null) {
            auditRecorder.record(null, action, Effect.ALLOW, reason, actorId, "user", targetUserId);
        }
    }

    private static String displayName(Create command, String username) {
        String name = command.displayName() == null ? "" : command.displayName().trim();
        return name.isEmpty() ? username : name;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static List<String> toList(String commaSeparated) {
        if (commaSeparated == null || commaSeparated.isBlank()) {
            return List.of();
        }
        return List.of(commaSeparated.split(","));
    }

    private static String placeholders(int n) {
        return String.join(",", java.util.Collections.nCopies(n, "?"));
    }

    /** 参数拼接：prefix 在 SQL 里位于 IN 之前时用（IN 的占位参数必须按 SQL 顺序排在后面）。 */
    private static Object[] concat(java.util.List<?> prefix, List<byte[]> inIds) {
        Object[] all = new Object[prefix.size() + inIds.size()];
        for (int i = 0; i < prefix.size(); i++) {
            all[i] = prefix.get(i);
        }
        for (int i = 0; i < inIds.size(); i++) {
            all[prefix.size() + i] = inIds.get(i);
        }
        return all;
    }

    private static Object[] concat(List<byte[]> first, Object... rest) {
        Object[] all = new Object[first.size() + rest.length];
        for (int i = 0; i < first.size(); i++) {
            all[i] = first.get(i);
        }
        System.arraycopy(rest, 0, all, first.size(), rest.length);
        return all;
    }
}
