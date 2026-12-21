package io.specferry.apps.server.auth;

import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.policy.Action;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * {@link BootstrapService} 实现（docs/04 §1 生命周期、§2.1 默认角色模板的 P0 子集）。
 *
 * <p>单个事务内完成：锁定引导码单行（并发兑换串行化）→ 实例管理员存在性检查 → 引导码校验
 * （SHA-256 常量时间比对、未过期、未使用）→ 创建 {@code user_account}/{@code identity}（Argon2id
 * 摘要，参数按 OWASP Argon2id 推荐）→ 创建默认空间 {@code default} 与成员关系 → 写入内置
 * {@code admin}（全部权限码）与 {@code developer} 两套角色 → 绑定管理员 → 标记引导码已用。
 * 任一步失败整体回滚，引导码保持未用状态。
 */
public class BootstrapServiceImpl implements BootstrapService {

    /** 初始化密码长度下限。 */
    static final int MIN_PASSWORD_LENGTH = 3;

    /** developer 内置角色授予的权限码（docs/04 §2.1「开发者」列的 P0 子集）。 */
    public static final List<Action> DEVELOPER_ACTIONS = List.of(
            Action.CONTRACT_READ, Action.CONTRACT_WRITE, Action.MANUAL_WRITE, Action.TEST_WRITE,
            Action.REQUEST_RUN, Action.ENVIRONMENT_USE, Action.PROJECT_EXPORT, Action.PROJECT_SYNC,
            Action.PROPOSAL_CREATE);

    private static final String SELECT_BOOTSTRAP_FOR_UPDATE =
            "SELECT code_hash, expires_at, used_at FROM " + AuthSchema.TABLE_INSTANCE_BOOTSTRAP + " FOR UPDATE";

    private static final String MARK_BOOTSTRAP_USED =
            "UPDATE " + AuthSchema.TABLE_INSTANCE_BOOTSTRAP + " SET used_at = ? WHERE code_hash = ?";

    private static final String SELECT_WORKSPACE_BY_SLUG =
            "SELECT id FROM " + AuthSchema.TABLE_WORKSPACE + " WHERE slug = ?";

    private static final String INSERT_WORKSPACE =
            "INSERT INTO " + AuthSchema.TABLE_WORKSPACE + "(id, slug, state) VALUES (?, ?, ?)";

    private static final String INSERT_MEMBER =
            "INSERT INTO " + AuthSchema.TABLE_WORKSPACE_MEMBER + "(workspace_id, user_id, state, joined_at)"
                    + " VALUES (?, ?, ?, ?)";

    private static final String SELECT_BUILTIN_ROLE =
            "SELECT id FROM " + AuthSchema.TABLE_ROLE + " WHERE workspace_id = ? AND code = ? AND builtin = TRUE";

    private static final String INSERT_ROLE =
            "INSERT INTO " + AuthSchema.TABLE_ROLE + "(workspace_id, id, code, builtin, kind, display_name)"
                    + " VALUES (?, ?, ?, TRUE, ?, ?)";

    private static final String INSERT_ROLE_ACTION =
            "INSERT INTO " + AuthSchema.TABLE_ROLE_ACTION + "(role_id, action) VALUES (?, ?)"
                    + " ON DUPLICATE KEY UPDATE action = VALUES(action)";

    private static final String INSERT_ROLE_BINDING =
            "INSERT INTO " + AuthSchema.TABLE_ROLE_BINDING
                    + "(workspace_id, subject_type, subject_id, scope_type, scope_id, role_id, expires_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, NULL)"
                    + " ON DUPLICATE KEY UPDATE role_id = VALUES(role_id)";

    private final JdbcTemplate jdbcTemplate;

    private final PasswordEncoder passwordEncoder;

    private final AuthAuditRecorder auditRecorder;

    /** 开放注册开关（docs/24 §4.4）：数据库行优先，回落配置，默认关闭。 */
    private final io.specferry.apps.server.service.InstanceSettingService settings;

    /** 密码最短长度（配置 specferry.auth.min-password-length，默认 8；本机为 3）。 */
    private final int minPasswordLength;

    /** 建号写入（docs/25 §4.2 抽取）：写 user_account + identity（Argon2id 摘要），本类委托之。 */
    private final io.specferry.apps.server.service.AccountProvisioningService provisioning;

    public BootstrapServiceImpl(JdbcTemplate jdbcTemplate, PasswordEncoder passwordEncoder,
            AuthAuditRecorder auditRecorder, io.specferry.apps.server.service.InstanceSettingService settings,
            int minPasswordLength, io.specferry.apps.server.service.AccountProvisioningService provisioning) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.passwordEncoder = Objects.requireNonNull(passwordEncoder, "passwordEncoder must not be null");
        this.auditRecorder = Objects.requireNonNull(auditRecorder, "auditRecorder must not be null");
        this.settings = settings;
        this.minPasswordLength = minPasswordLength;
        this.provisioning = Objects.requireNonNull(provisioning, "provisioning must not be null");
    }

    @Override
    public boolean hasInstanceAdmin() {
        Long count = jdbcTemplate.queryForObject(AuthSchema.SQL_HAS_INSTANCE_ADMIN, Long.class);
        return count != null && count > 0;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public BootstrapResult redeem(BootstrapCommand command) {
        validate(command);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        // a. 锁定引导码单行，串行化并发兑换；无行说明从未签发过引导码
        byte[] expectedHash = Sha256Digest.of(command.code().getBytes(java.nio.charset.StandardCharsets.UTF_8)).bytes();
        List<BootstrapRow> rows = jdbcTemplate.query(SELECT_BOOTSTRAP_FOR_UPDATE, (rs, rowNum) -> new BootstrapRow(
                rs.getBytes("code_hash"), toUtcInstant(rs.getObject("expires_at", LocalDateTime.class)),
                rs.getObject("used_at", LocalDateTime.class) == null ? null
                        : toUtcInstant(rs.getObject("used_at", LocalDateTime.class))));
        if (rows.isEmpty()) {
            throw new BootstrapCodeInvalidException("尚未生成引导码");
        }
        // b. 实例管理员存在性检查（docs/04 §1：仅在尚无实例管理员时兑换）
        if (hasInstanceAdmin()) {
            throw new BootstrapAlreadyDoneException("实例已完成初始化");
        }
        // c. 引导码校验：SHA-256 常量时间比对、未过期、未使用（docs/04 §1：一次性、短期）
        BootstrapRow row = rows.get(0);
        if (row.usedAt() != null || !MessageDigest.isEqual(row.codeHash(), expectedHash)
                || row.expiresAt() == null || row.expiresAt().isBefore(toUtcInstant(now))) {
            throw new BootstrapCodeInvalidException("引导码无效、已过期或已使用");
        }

        BootstrapResult result = createAccount(command.username(), command.displayName(), command.password(), now);
        // i. 标记已用（docs/04 §1：兑换后失效）
        int updated = jdbcTemplate.update(MARK_BOOTSTRAP_USED, now, row.codeHash());
        if (updated != 1) {
            throw new IllegalStateException("引导码标记失败");
        }

        auditRecorder.record(result.workspaceId(), AuthSchema.ACTION_AUTH_BOOTSTRAP,
                io.specferry.core.policy.Effect.ALLOW, "BOOTSTRAP_CODE_REDEEMED", result.userId(), null, null);
        return result;
    }

    @Override
    @Transactional
    public boolean createDefaultAdmin(String password) {
        if (hasInstanceAdmin() || jdbcTemplate.queryForObject("SELECT EXISTS(SELECT 1 FROM user_account)", Boolean.class)) {
            return false;
        }
        if (password == null || password.isBlank() || password.length() < minPasswordLength || password.length() > 128) {
            throw new IllegalArgumentException("初始管理员密码须为 " + minPasswordLength + "–128 位");
        }
        var result = createAccount("admin", "超级管理员", password, LocalDateTime.now(ZoneOffset.UTC));
        auditRecorder.record(result.workspaceId(), AuthSchema.ACTION_AUTH_BOOTSTRAP,
                io.specferry.core.policy.Effect.ALLOW, "DEFAULT_ADMIN_CREATED", result.userId(), null, null);
        return true;
    }

    @Override
    @Transactional
    public void register(String username, String password) {
        if (settings != null && !settings.allowRegister()) {
            // docs/24 §4.4：关闭后只有平台管理员能创建账号（403 语义）
            throw new org.springframework.security.access.AccessDeniedException("开放注册已关闭");
        }
        if (username == null || !username.matches("[a-zA-Z0-9_.-]{1,48}")) {
            throw new BootstrapRequestException("username", "用户名限 1–48 位字母、数字、点、下划线或短横线");
        }
        if (password == null || password.isBlank() || password.length() < minPasswordLength || password.length() > 128) {
            throw new BootstrapRequestException("password", "密码长度须为 " + minPasswordLength + "–128 位");
        }
        try {
            insertAccount(username, username, password, LocalDateTime.now(ZoneOffset.UTC));
        } catch (org.springframework.dao.DuplicateKeyException duplicate) {
            throw new BootstrapRequestException("username", "登录名已存在");
        }
    }

    private ObjectId insertAccount(String username, String displayName, String password, LocalDateTime now) {
        // d. 登录名占用预检 + e. user_account + identity（Argon2id 摘要，docs/04 §3）——委托给
        // AccountProvisioningService（docs/25 §4.2 抽取，行为与原实现一致）
        return provisioning.createLocalAccount(username, displayName, password, now);
    }

    private BootstrapResult createAccount(String username, String displayName, String password, LocalDateTime now) {
        ObjectId userId = insertAccount(username, displayName, password, now);

        // f. 默认空间与成员关系（docs/04 §1）
        ObjectId workspaceId = resolveOrCreateWorkspace();
        jdbcTemplate.update(INSERT_MEMBER, workspaceId.toBytes(), userId.toBytes(),
                AuthSchema.STATE_ACTIVE, now);

        // g. 内置角色：admin（全部项目权限码）与 developer（docs/24 §2：角色只拿本层权限）
        ObjectId adminRoleId = resolveOrCreateRole(workspaceId, AuthSchema.ROLE_ADMIN);
        grantActions(adminRoleId, Action.ofTier(Action.Tier.PROJECT));
        ObjectId developerRoleId = resolveOrCreateRole(workspaceId, AuthSchema.ROLE_DEVELOPER);
        grantActions(developerRoleId, DEVELOPER_ACTIONS.toArray(Action[]::new));

        // h. 管理员绑定：workspace 作用域（docs/04 §2）
        jdbcTemplate.update(INSERT_ROLE_BINDING, workspaceId.toBytes(), AuthSchema.SUBJECT_TYPE_USER,
                userId.toBytes(), AuthSchema.SCOPE_TYPE_WORKSPACE, workspaceId.toBytes(), adminRoleId.toBytes());

        // i. 平台管理员（docs/24 §4.1）：引导管理员 / 首启管理员即平台管理员，V14 起落在 instance_admin
        jdbcTemplate.update("INSERT INTO " + AuthSchema.TABLE_INSTANCE_ADMIN
                + "(user_id, granted_by, granted_at) VALUES (?, NULL, UTC_TIMESTAMP(6))", userId.toBytes());

        return new BootstrapResult(userId, username, displayName, workspaceId);
    }

    /** 请求级校验：密码长度下限（Bean Validation 覆盖 API 路径，这里兜底服务直调场景）。 */
    private void validate(BootstrapCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        requireText(command.code(), "code");
        requireText(command.username(), "username");
        requireText(command.displayName(), "displayName");
        if (command.password() == null || command.password().length() < minPasswordLength) {
            throw new BootstrapRequestException("password", "密码至少 " + minPasswordLength + " 位");
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new BootstrapRequestException(field, field + " 不能为空");
        }
    }

    private ObjectId resolveOrCreateWorkspace() {
        List<byte[]> existing = jdbcTemplate.query(SELECT_WORKSPACE_BY_SLUG,
                (rs, rowNum) -> rs.getBytes("id"), AuthSchema.DEFAULT_WORKSPACE_SLUG);
        if (!existing.isEmpty()) {
            return ObjectId.fromBytes(existing.get(0));
        }
        ObjectId workspaceId = ObjectId.newId();
        jdbcTemplate.update(INSERT_WORKSPACE, workspaceId.toBytes(), AuthSchema.DEFAULT_WORKSPACE_SLUG,
                AuthSchema.STATE_ACTIVE);
        return workspaceId;
    }

    /** 查询空间内同码内置角色，不存在时创建；返回角色 ID。内置角色只拿本层权限（docs/24 §2）。 */
    private ObjectId resolveOrCreateRole(ObjectId workspaceId, String code) {
        List<byte[]> existing = jdbcTemplate.query(SELECT_BUILTIN_ROLE,
                (rs, rowNum) -> rs.getBytes("id"), workspaceId.toBytes(), code);
        if (!existing.isEmpty()) {
            return ObjectId.fromBytes(existing.get(0));
        }
        ObjectId roleId = ObjectId.newId();
        String kind = AuthSchema.ROLE_SPACE_ADMIN.equals(code) ? "SPACE" : "PROJECT";
        String label = AuthSchema.ROLE_SPACE_ADMIN.equals(code) ? "空间管理员"
                : AuthSchema.ROLE_ADMIN.equals(code) ? "项目管理员" : "开发者";
        jdbcTemplate.update(INSERT_ROLE, workspaceId.toBytes(), roleId.toBytes(), code, kind, label);
        return roleId;
    }

    private void grantActions(ObjectId roleId, Action[] actions) {
        jdbcTemplate.batchUpdate(INSERT_ROLE_ACTION, Arrays.asList(actions), actions.length,
                (ps, action) -> {
                    ps.setBytes(1, roleId.toBytes());
                    ps.setString(2, action.code());
                });
    }

    private static java.time.Instant toUtcInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    /** 引导码单行。 */
    private record BootstrapRow(byte[] codeHash, java.time.Instant expiresAt, java.time.Instant usedAt) {
    }
}
