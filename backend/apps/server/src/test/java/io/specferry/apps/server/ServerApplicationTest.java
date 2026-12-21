package io.specferry.apps.server;

import io.specferry.apps.server.auth.AuthAuditRecorder;
import io.specferry.apps.server.auth.BootstrapService;
import io.specferry.apps.server.auth.InstanceAdminGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.service.InstanceSettingService;
import io.specferry.apps.server.service.InstanceUserManagementService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 完整上下文在不接数据库时也能启动（排除数据源与迁移自动配置），且不会因缺少登录实现而生成默认账号。
 * 需要真实 MySQL 的验证不进默认测试集，见 deploy/README.md。
 *
 * <p>auth 栈的存储实现按 {@code @ConditionalOnBean(JdbcTemplate)} 注册，本上下文里缺席——
 * 控制器仍需装配，故以 Mockito 补齐这些依赖（其行为断言归各自的切片/集成测试）。
 */
@SpringBootTest(properties = {
        "spring.autoconfigure.exclude="
                + "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration",
        // 没有数据源就没有 db 健康指示器，健康分组的成员校验仅在此关闭；生产保持严格校验
        "management.endpoint.health.validate-group-membership=false"
})
@AutoConfigureMockMvc
class ServerApplicationTest {

    @MockitoBean
    private BootstrapService bootstrapService;

    @MockitoBean
    private InstanceSettingService instanceSettingService;

    @MockitoBean
    private InstanceAdminGuard instanceAdminGuard;

    @MockitoBean
    private AuthAuditRecorder authAuditRecorder;

    @MockitoBean
    private UserDirectory userDirectory;

    @MockitoBean
    private InstanceUserManagementService instanceUserManagementService;

    // docs/25（第三方登录）的 auth.external 栈同样按 @ConditionalOnBean(JdbcTemplate) 注册：
    // 外部登录与管理入口的控制器依赖经 Mockito 补齐，行为断言归各自的切片/集成测试
    @MockitoBean
    private io.specferry.apps.server.auth.external.LoginProviderService loginProviderService;

    @MockitoBean
    private io.specferry.apps.server.auth.external.ExternalLoginService externalLoginService;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MockMvc mvc;

    @Test
    void noDefaultAccountIsCreated() {
        // docs/04 §1：首次安装无默认密码——既不生成 InMemoryUserDetailsManager 兜底账号，
        // 也没有任何 UserDetailsService 提供默认凭据
        assertThat(context.getBeansOfType(InMemoryUserDetailsManager.class)).isEmpty();
        assertThat(context.getBeanProvider(UserDetailsService.class).getIfAvailable()).isNull();
    }

    @Test
    void healthProbeIsPublic() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void otherActuatorEndpointsRequireAuthentication() throws Exception {
        mvc.perform(get("/actuator/info"))
                .andExpect(status().isUnauthorized());
    }
}
