package io.specferry.apps.server.auth;

import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.AuthenticationFailed;
import io.specferry.core.policy.IdentityProvider;
import io.specferry.core.policy.LoginContext;
import io.specferry.core.policy.VerifiedIdentity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link IdentityProvider} 的本地实现（docs/04 §3「身份登录」开源行）：JdbcTemplate 直查
 * {@code identity}/{@code user_account}，密码以 Argon2id 摘要比对（OWASP 密码存储推荐的
 * m=19MiB、t=2、p=1 参数，见 {@code AuthAutoConfiguration}）。
 *
 * <p>对外不区分「账号不存在」「账号停用」与「密码错误」，统一抛 {@link AuthenticationFailed}，
 * 具体原因码仅供审计；返回前凭据已从 {@link LoginContext} 抹除。账号不存在、已停用或无密码摘要
 * 时同样执行一次与真实校验等价参数的 Argon2 比对（使用懒生成一次的占位摘要），降低按响应耗时
 * 枚举账号的差异。
 */
public class JdbcIdentityProvider implements IdentityProvider {

    /** 审计原因码：账号不存在 / 已停用 / 密码不匹配（对外统一为「凭据无效」）。 */
    static final String REASON_UNKNOWN_USER = "AUTH_UNKNOWN_USER";
    static final String REASON_ACCOUNT_DISABLED = "AUTH_ACCOUNT_DISABLED";
    static final String REASON_BAD_PASSWORD = "AUTH_BAD_PASSWORD";

    private static final String SELECT_IDENTITY =
            "SELECT i.user_id, u.state, i.password_hash FROM " + AuthSchema.TABLE_IDENTITY + " i"
                    + " JOIN " + AuthSchema.TABLE_USER_ACCOUNT + " u ON u.id = i.user_id"
                    + " WHERE i.issuer = ? AND i.subject = ?";

    private final JdbcTemplate jdbcTemplate;

    private final PasswordEncoder passwordEncoder;

    /** 占位密码摘要：首次失败路径需要时生成一次，避免启动即做 Argon2 编码拖慢启动。 */
    private volatile String dummyPasswordHash;

    public JdbcIdentityProvider(JdbcTemplate jdbcTemplate, PasswordEncoder passwordEncoder) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.passwordEncoder = Objects.requireNonNull(passwordEncoder, "passwordEncoder must not be null");
    }

    @Override
    public VerifiedIdentity authenticate(LoginContext context) {
        char[] credential = context.credential();
        try {
            List<IdentityRow> rows = jdbcTemplate.query(SELECT_IDENTITY, (rs, rowNum) -> new IdentityRow(
                    ObjectId.fromBytes(rs.getBytes("user_id")),
                    rs.getString("state"),
                    rs.getString("password_hash")),
                    context.issuer(), context.subject());
            if (rows.isEmpty()) {
                matchesDummy(credential);
                throw new AuthenticationFailed(REASON_UNKNOWN_USER);
            }
            IdentityRow row = rows.get(0);
            if (!AuthSchema.STATE_ACTIVE.equals(row.state())) {
                matchesDummy(credential);
                throw new AuthenticationFailed(REASON_ACCOUNT_DISABLED);
            }
            // 非本地身份没有密码摘要（docs/04 §2：仅本地身份有密码摘要），视为凭据无效
            if (row.passwordHash() == null) {
                matchesDummy(credential);
                throw new AuthenticationFailed(REASON_BAD_PASSWORD);
            }
            if (!passwordEncoder.matches(new String(credential), row.passwordHash())) {
                throw new AuthenticationFailed(REASON_BAD_PASSWORD);
            }
            return new VerifiedIdentity(row.userId(), context.issuer(), context.subject());
        } finally {
            // 凭据只保留在内存，用完即抹（LoginContext 契约）
            Arrays.fill(credential, '\0');
        }
    }

    /** 对占位摘要执行一次真实参数比对，使失败路径耗时接近正常密码校验。 */
    private void matchesDummy(char[] credential) {
        passwordEncoder.matches(new String(credential), dummyPasswordHash());
    }

    /** 懒生成一次占位摘要（双检锁保证并发安全）。 */
    private String dummyPasswordHash() {
        String hash = dummyPasswordHash;
        if (hash == null) {
            synchronized (this) {
                hash = dummyPasswordHash;
                if (hash == null) {
                    hash = passwordEncoder.encode("specferry-dummy-credential-" + UUID.randomUUID());
                    dummyPasswordHash = hash;
                }
            }
        }
        return hash;
    }

    /** identity 联查行。 */
    private record IdentityRow(ObjectId userId, String state, String passwordHash) {
    }
}
