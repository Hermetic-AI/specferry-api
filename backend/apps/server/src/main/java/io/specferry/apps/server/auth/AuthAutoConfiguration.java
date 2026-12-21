package io.specferry.apps.server.auth;

import io.specferry.core.policy.AuditSink;
import io.specferry.core.policy.IdentityProvider;
import io.specferry.core.policy.PolicyProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 认证域自动配置（docs/04 §3「身份登录」开源行）。
 *
 * <p>本模块的 bean 依赖 {@code JdbcTemplate}（JdbcIdentityProvider / JdbcUserDirectory 等 JdbcTemplate
 * 直查），以自动配置形式注册（注册文件见 {@code META-INF/spring/...AutoConfiguration.imports}），与
 * adapters:mysql 的装配口径一致：上下文没有数据源时（如免库启动测试）整体回退，
 * {@code AuthController} 与 {@code ChangeServiceImpl} 经 {@code ObjectProvider} 感知缺席。
 */
@AutoConfiguration(after = JdbcTemplateAutoConfiguration.class)
@ConditionalOnBean(JdbcTemplate.class)
public class AuthAutoConfiguration {

    /**
     * 密码摘要：Argon2id，参数取 OWASP 密码存储推荐的 m=19MiB、t=2、p=1
     * （spring-security-crypto 对应的 Spring Security 5.8 默认值，docs/04 §3）。
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    }

    @Bean
    public IdentityProvider identityProvider(JdbcTemplate jdbcTemplate, PasswordEncoder passwordEncoder) {
        return new JdbcIdentityProvider(jdbcTemplate, passwordEncoder);
    }

    @Bean
    public ProfileService profileService(JdbcTemplate jdbcTemplate) {
        return new ProfileService(jdbcTemplate);
    }

    @Bean
    public UserDirectory userDirectory(JdbcTemplate jdbcTemplate) {
        return new JdbcUserDirectory(jdbcTemplate);
    }

    @Bean
    public AuthAuditRecorder authAuditRecorder(JdbcTemplate jdbcTemplate, ObjectProvider<AuditSink> auditSink) {
        return new JdbcAuthAuditRecorder(jdbcTemplate, auditSink);
    }

    @Bean
    public ProjectAccessGuard projectAccessGuard(JdbcTemplate jdbcTemplate,
            ObjectProvider<PolicyProvider> policyProvider, ObjectProvider<AuditSink> auditSink) {
        return new JdbcProjectAccessGuard(jdbcTemplate, policyProvider, auditSink);
    }

    @Bean
    public AuthService authService(IdentityProvider identityProvider, UserDirectory userDirectory,
            LoginRateLimiter rateLimiter, AuthAuditRecorder auditRecorder) {
        return new AuthServiceImpl(identityProvider, userDirectory, rateLimiter, auditRecorder);
    }

    @Bean
    public BootstrapService bootstrapService(JdbcTemplate jdbcTemplate, PasswordEncoder passwordEncoder,
            AuthAuditRecorder auditRecorder) {
        return new BootstrapServiceImpl(jdbcTemplate, passwordEncoder, auditRecorder);
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            name = "specferry.auth.legacy-bootstrap", havingValue = "false", matchIfMissing = true)
    org.springframework.boot.ApplicationRunner defaultAdministrator(BootstrapService service,
            @org.springframework.beans.factory.annotation.Value("${SPECFERRY_ADMIN_PASSWORD:}") String configured) {
        return args -> {
            boolean generated = configured.isEmpty();
            String password = generated ? java.util.UUID.randomUUID().toString() : configured;
            if (service.createDefaultAdmin(password) && generated) {
                System.out.println("首次启动，已创建 admin，初始密码仅显示一次：" + password);
            }
        };
    }
}
