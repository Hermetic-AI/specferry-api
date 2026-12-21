package io.specferry.apps.server.auth;

import io.specferry.core.policy.AuthenticationFailed;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** 个人资料只按认证主体读写，联系邮箱不进入成员目录。 */
public class ProfileService {
    private final JdbcTemplate jdbc;

    public ProfileService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Profile(String userId, String username, String displayName, String email, String avatar,
            boolean instanceAdmin, boolean mustChangePassword) {}

    public record Update(
            @NotBlank String expectedUserId,
            @NotBlank(message = "请填写显示名")
            @Size(max = 64, message = "显示名最多 64 个字符")
            @Pattern(regexp = "[^\\p{Cc}]+", message = "显示名不能包含控制字符")
            String displayName,
            @Email(message = "请输入有效的邮箱地址")
            @Size(max = 254, message = "邮箱地址过长") String email,
            @NotBlank @Pattern(regexp = "portrait|blue|teal|violet|amber|rose", message = "请选择有效头像")
            String avatar) {
        public Update {
            displayName = displayName == null ? null : displayName.strip();
            email = email == null || email.isBlank() ? null : email.strip();
        }
    }

    public Profile current(AuthenticatedUser user) {
        return jdbc.query("""
                        SELECT u.display_name, u.contact_email, u.avatar, u.must_change_password,
                          EXISTS (SELECT 1 FROM instance_admin ia WHERE ia.user_id = u.id) AS admin
                        FROM user_account u WHERE u.id = ? AND u.state = ?""",
                (rs, i) -> new Profile(user.userId().value(), user.username(), rs.getString("display_name"),
                        rs.getString("contact_email"), rs.getString("avatar"),
                        rs.getBoolean("admin"), rs.getBoolean("must_change_password")),
                user.userId().toBytes(), AuthSchema.STATE_ACTIVE)
                .stream().findFirst().orElseThrow(() -> new AuthenticationFailed("AUTH_UNKNOWN_SUBJECT"));
    }

    @Transactional
    public Profile update(AuthenticatedUser user, Update input) {
        // 同一浏览器的其他标签页可能已经切换账号。
        if (!user.userId().value().equals(input.expectedUserId())) {
            throw new AuthenticationFailed("AUTH_ACCOUNT_CHANGED");
        }
        jdbc.update("UPDATE user_account SET display_name = ?, contact_email = ?, avatar = ? WHERE id = ? AND state = ?",
                input.displayName(), input.email(), input.avatar(), user.userId().toBytes(), AuthSchema.STATE_ACTIVE);
        return current(user);
    }
}
