package io.specferry.apps.server.auth;

import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.AuthenticationFailed;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link UserDirectory} 的 JDBC 实现：{@code identity} 联 {@code user_account} 直查（docs/04 §2）。
 */
public class JdbcUserDirectory implements UserDirectory {

    /** 按登录名查询用户（不限状态，供审计归属等场景）。 */
    private static final String SELECT_BY_SUBJECT =
            "SELECT u.id, u.display_name, u.must_change_password FROM " + AuthSchema.TABLE_IDENTITY + " i"
                    + " JOIN " + AuthSchema.TABLE_USER_ACCOUNT + " u ON u.id = i.user_id"
                    + " WHERE i.issuer = ? AND i.subject = ?";

    /** 按登录名查询有效用户（提交主体必须处于激活状态）。 */
    private static final String SELECT_ACTIVE_BY_SUBJECT =
            SELECT_BY_SUBJECT + " AND u.state = ?";

    private final JdbcTemplate jdbcTemplate;

    public JdbcUserDirectory(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public Optional<UserRecord> byUsername(String username) {
        List<UserRecord> rows = jdbcTemplate.query(SELECT_BY_SUBJECT, (rs, rowNum) -> new UserRecord(
                ObjectId.fromBytes(rs.getBytes("id")),
                rs.getString("display_name"),
                rs.getBoolean("must_change_password")),
                AuthSchema.ISSUER_LOCAL, username);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public UserRecord requireByUsername(String username) {
        List<UserRecord> rows = jdbcTemplate.query(SELECT_ACTIVE_BY_SUBJECT, (rs, rowNum) -> new UserRecord(
                ObjectId.fromBytes(rs.getBytes("id")),
                rs.getString("display_name"),
                rs.getBoolean("must_change_password")),
                AuthSchema.ISSUER_LOCAL, username, AuthSchema.STATE_ACTIVE);
        if (rows.isEmpty()) {
            // 对外统一 401，不区分「不存在」与「已停用」（docs/04 §3）
            throw new AuthenticationFailed("AUTH_UNKNOWN_SUBJECT");
        }
        return rows.get(0);
    }
}
