package io.specferry.apps.server.service;

import io.specferry.apps.server.auth.AuthSchema;
import io.specferry.apps.server.auth.external.ProvisionConfig;
import io.specferry.core.model.ObjectId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

/**
 * 账号与身份写入（docs/25 §4.2 第一批）：从 {@code BootstrapServiceImpl} 的建号逻辑抽出，
 * 供引导兑换与第三方登录自动建号共用。
 *
 * <p>本地账号：写 {@code user_account} + {@code identity}（Argon2id 摘要，docs/04 §3），登录名占用
 * 预检由 {@code identity UNIQUE(issuer,subject)} 兜底并发。第三方账号：{@code password_hash} 留空
 * （没有本地密码，只能用第三方方式登录，停用后无法在「用户」页重置密码）。
 *
 * <p>与 {@link InstanceSettingService} 同款：具体类，由 {@code AuthAutoConfiguration} 在装配了
 * {@code JdbcTemplate} 时手工装配，免库上下文整体回退。
 */
public class AccountProvisioningService {

    private static final Logger log = LoggerFactory.getLogger(AccountProvisioningService.class);

    private static final String INSERT_USER =
            "INSERT INTO " + AuthSchema.TABLE_USER_ACCOUNT + "(id, display_name, state, created_at)"
                    + " VALUES (?, ?, ?, ?)";

    private static final String INSERT_USER_WITH_EMAIL =
            "INSERT INTO " + AuthSchema.TABLE_USER_ACCOUNT + "(id, display_name, state, created_at, contact_email)"
                    + " VALUES (?, ?, ?, ?, ?)";

    private static final String INSERT_IDENTITY =
            "INSERT INTO " + AuthSchema.TABLE_IDENTITY + "(user_id, issuer, subject, password_hash)"
                    + " VALUES (?, ?, ?, ?)";

    private static final String SELECT_IDENTITY_BY_SUBJECT =
            "SELECT COUNT(*) FROM " + AuthSchema.TABLE_IDENTITY + " WHERE issuer = ? AND subject = ?";

    private final JdbcTemplate jdbcTemplate;

    private final PasswordEncoder passwordEncoder;

    public AccountProvisioningService(JdbcTemplate jdbcTemplate, PasswordEncoder passwordEncoder) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.passwordEncoder = Objects.requireNonNull(passwordEncoder, "passwordEncoder must not be null");
    }

    /**
     * 创建本地账号（登录名 + 密码）：登录名占用预检后写 {@code user_account} 与
     * {@code identity}（Argon2id 摘要）。行为与抽取前的 {@code BootstrapServiceImpl.insertAccount} 一致。
     *
     * @throws io.specferry.apps.server.auth.BootstrapRequestException 登录名已存在（field=username）
     */
    public ObjectId createLocalAccount(String username, String displayName, String password, LocalDateTime now) {
        // 登录名占用预检（identity UNIQUE(issuer,subject) 兜底并发）
        if (countByIdentity(AuthSchema.ISSUER_LOCAL, username) > 0) {
            throw new io.specferry.apps.server.auth.BootstrapRequestException("username", "登录名已存在");
        }
        return insertAccount(displayName, AuthSchema.ISSUER_LOCAL, username,
                passwordEncoder.encode(password), null, now);
    }

    /**
     * 为第三方身份创建账号（docs/25 §3.4）：状态正常、没有本地密码、平台角色固定为无；邮箱来自
     * 对方返回（可为 null）。身份行由 UNIQUE(issuer,subject) 兜底并发首登。
     *
     * @param issuer      平台侧签发方（{@code provider:<code>}）
     * @param subject     对方的稳定账号标识
     * @param displayName 展示名（来自对方，回退用 subject）
     * @param email       联系邮箱，可为 null
     * @return 新账号 ID
     */
    public ObjectId createExternalAccount(String issuer, String subject, String displayName, String email) {
        String name = displayName == null || displayName.isBlank() ? subject : displayName.trim();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        // 登录名占用预检：本地身份行以「无密码」形态占用这个名字（不与任何本地账号合并）
        if (countByIdentity(AuthSchema.ISSUER_LOCAL, subject) > 0) {
            throw new io.specferry.core.policy.AuthenticationFailed("AUTH_SUBJECT_TAKEN");
        }
        ObjectId userId = ObjectId.newId();
        if (email == null || email.isBlank()) {
            jdbcTemplate.update(INSERT_USER, userId.toBytes(), name, AuthSchema.STATE_ACTIVE, now);
        } else {
            jdbcTemplate.update(INSERT_USER_WITH_EMAIL, userId.toBytes(), name, AuthSchema.STATE_ACTIVE,
                    now, email.trim());
        }
        // 第三方身份：签发方 provider:<code>，没有本地密码
        jdbcTemplate.update(INSERT_IDENTITY, userId.toBytes(), issuer, subject, null);
        // 本地身份占名行：password_hash 留空——本地登录会按「凭据无效」拒绝（JdbcIdentityProvider
        // 对无摘要的身份一律拒绝），但提交主体解析（UserDirectory.requireByUsername 按本地身份查）、
        // 空间成员按登录名添加、管理员重置密码等管理动作都能找到这个人。管理员重置密码后，
        // 该账号即可用本地密码登录，与第三方方式并存，仍不与任何既有本地账号合并。
        jdbcTemplate.update(INSERT_IDENTITY, userId.toBytes(), AuthSchema.ISSUER_LOCAL, subject, null);
        return userId;
    }

    /**
     * 第三方首登的自动建号（docs/25 §3.4，单个事务）：建账号与身份 → 按默认设置加入指定空间并授予
     * 空间角色与空间内项目角色。不建个人空间（个人空间依赖本地 identity，外部账号没有）；配置的空间
     * 不存在或角色无效时跳过该默认项并记日志，不阻断登录。
     *
     * @return 新账号 ID
     */
    @Transactional(rollbackFor = Exception.class)
    public ObjectId provisionExternalAccount(String issuer, String subject, String displayName, String email,
            ProvisionConfig provision) {
        ObjectId userId = createExternalAccount(issuer, subject, displayName, email);
        applyDefaults(userId, provision);
        return userId;
    }

    /** 按登录方式的默认设置加入空间并授予两字段角色（写法对齐 InstanceUserManagementServiceImpl）。 */
    private void applyDefaults(ObjectId userId, ProvisionConfig provision) {
        if (provision == null || provision.joinSpace() == null) {
            return;
        }
        // joinSpace 兼容 slug 与 workspaceId 两种写法（页面上拿到的通常是 ID）
        List<byte[]> workspaces = jdbcTemplate.query(
                "SELECT id FROM " + AuthSchema.TABLE_WORKSPACE + " WHERE (slug = ? OR id = ?) AND state = ?",
                (rs, i) -> rs.getBytes("id"), provision.joinSpace(), provision.joinSpace(), AuthSchema.STATE_ACTIVE);
        if (workspaces.isEmpty()) {
            log.warn("自动建号：配置的默认空间 {} 不存在或未启用，跳过加入", provision.joinSpace());
            return;
        }
        byte[] workspaceId = workspaces.get(0);
        jdbcTemplate.update("INSERT INTO " + AuthSchema.TABLE_WORKSPACE_MEMBER
                        + "(workspace_id, user_id, state, joined_at) VALUES (?, ?, ?, UTC_TIMESTAMP(6))"
                        + " ON DUPLICATE KEY UPDATE state = 'ACTIVE'",
                workspaceId, userId.toBytes(), AuthSchema.STATE_ACTIVE);
        grantScopedRole(workspaceId, userId, "SPACE", provision.spaceRole(), "spaceRole");
        grantScopedRole(workspaceId, userId, "PROJECT", provision.projectRole(), "projectRole");
    }

    /** 按 code 写一条 workspace 作用域绑定；角色不存在或层不匹配时记日志跳过，不阻断登录。 */
    private void grantScopedRole(byte[] workspaceId, ObjectId userId, String kind, String code, String field) {
        if (code == null || code.isBlank()) {
            return;
        }
        List<byte[]> roles = jdbcTemplate.query(
                "SELECT id FROM " + AuthSchema.TABLE_ROLE + " WHERE workspace_id = ? AND code = ? AND kind = ?",
                (rs, i) -> rs.getBytes("id"), workspaceId, code.trim(), kind);
        if (roles.isEmpty()) {
            log.warn("自动建号：空间里不存在 kind={} 的角色 {}，跳过授予", kind, code);
            return;
        }
        jdbcTemplate.update("INSERT INTO " + AuthSchema.TABLE_ROLE_BINDING
                        + "(workspace_id, subject_type, subject_id, scope_type, scope_id, role_id)"
                        + " VALUES (?, 'user', ?, 'workspace', ?, ?)"
                        + " ON DUPLICATE KEY UPDATE role_id = VALUES(role_id)",
                workspaceId, userId.toBytes(), workspaceId, roles.get(0));
    }

    private ObjectId insertAccount(String displayName, String issuer, String subject, String passwordHash,
            String contactEmail, LocalDateTime now) {
        ObjectId userId = ObjectId.newId();
        if (contactEmail == null) {
            jdbcTemplate.update(INSERT_USER, userId.toBytes(), displayName, AuthSchema.STATE_ACTIVE, now);
        } else {
            jdbcTemplate.update(INSERT_USER_WITH_EMAIL, userId.toBytes(), displayName, AuthSchema.STATE_ACTIVE,
                    now, contactEmail);
        }
        jdbcTemplate.update(INSERT_IDENTITY, userId.toBytes(), issuer, subject, passwordHash);
        return userId;
    }

    private long countByIdentity(String issuer, String subject) {
        Long count = jdbcTemplate.queryForObject(SELECT_IDENTITY_BY_SUBJECT, Long.class, issuer, subject);
        return count == null ? 0L : count;
    }
}
