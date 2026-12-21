package io.specferry.apps.server.auth;

import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.AuthenticationFailed;
import io.specferry.core.policy.Effect;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.util.List;
import java.util.Objects;

/**
 * 本人改密（docs/24 §4.4 首登改密）。校验当前密码 → 校验新密码策略（最短长度由
 * {@code specferry.auth.min-password-length} 配置，默认 8）→ 更新 {@code identity.password_hash}
 * 并清除 {@code must_change_password} → 审计 {@code auth.password_change}。撤销「其他」会话由
 * Controller 在事务提交后完成（当前会话保留）。
 */
public class PasswordService {

    /** 临时密码字符集：去掉易混淆字符的小写字母 + 数字。 */
    private static final String TEMP_PASSWORD_ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789";

    private static final int TEMP_PASSWORD_LENGTH = 12;

    private static final SecureRandom RANDOM = new SecureRandom();

    private static final String SELECT_PASSWORD_HASH =
            "SELECT password_hash FROM " + AuthSchema.TABLE_IDENTITY
                    + " WHERE issuer = ? AND subject = ?";

    private final JdbcTemplate jdbcTemplate;

    private final PasswordEncoder passwordEncoder;

    private final AuthAuditRecorder auditRecorder;

    private final int minPasswordLength;

    public PasswordService(JdbcTemplate jdbcTemplate, PasswordEncoder passwordEncoder,
            AuthAuditRecorder auditRecorder, int minPasswordLength) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.passwordEncoder = Objects.requireNonNull(passwordEncoder, "passwordEncoder must not be null");
        this.auditRecorder = auditRecorder;
        this.minPasswordLength = minPasswordLength;
    }

    /**
     * 修改当前用户密码。
     *
     * @throws AuthenticationFailed 当前密码不正确（401，对外统一「凭据无效」）
     * @throws io.specferry.apps.server.auth.BootstrapRequestException 新密码不满足策略（422）
     */
    @Transactional(rollbackFor = Exception.class)
    public void change(AuthenticatedUser actor, String currentPassword, String newPassword) {
        List<String> hashes = jdbcTemplate.queryForList(SELECT_PASSWORD_HASH, String.class,
                AuthSchema.ISSUER_LOCAL, actor.username());
        String currentHash = hashes.isEmpty() ? null : hashes.get(0);
        if (currentHash == null || !passwordEncoder.matches(
                currentPassword == null ? "" : currentPassword, currentHash)) {
            throw new AuthenticationFailed("AUTH_BAD_PASSWORD");
        }
        if (newPassword == null || newPassword.isBlank()
                || newPassword.length() < minPasswordLength || newPassword.length() > 128) {
            throw new BootstrapRequestException("newPassword", "密码长度须为 " + minPasswordLength + "–128 位");
        }
        jdbcTemplate.update("UPDATE " + AuthSchema.TABLE_IDENTITY + " SET password_hash = ?"
                        + " WHERE issuer = ? AND subject = ?",
                passwordEncoder.encode(newPassword), AuthSchema.ISSUER_LOCAL, actor.username());
        jdbcTemplate.update("UPDATE " + AuthSchema.TABLE_USER_ACCOUNT
                + " SET must_change_password = FALSE WHERE id = ?", actor.userId().toBytes());
        if (auditRecorder != null) {
            auditRecorder.record(null, "auth.password_change", Effect.ALLOW, "PASSWORD_CHANGED",
                    actor.userId(), null, null);
        }
    }

    /** 生成一次性临时密码（12 位，只显示一次，下次登录强制改密）。 */
    public static String generateTemporaryPassword() {
        StringBuilder sb = new StringBuilder(TEMP_PASSWORD_LENGTH);
        for (int i = 0; i < TEMP_PASSWORD_LENGTH; i++) {
            sb.append(TEMP_PASSWORD_ALPHABET.charAt(RANDOM.nextInt(TEMP_PASSWORD_ALPHABET.length())));
        }
        return sb.toString();
    }
}
