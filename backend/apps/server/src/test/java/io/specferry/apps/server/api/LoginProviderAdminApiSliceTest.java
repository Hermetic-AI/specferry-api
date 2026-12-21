package io.specferry.apps.server.api;

import io.specferry.apps.server.auth.AuthAuditRecorder;
import io.specferry.apps.server.auth.AuthenticatedUser;
import io.specferry.apps.server.auth.external.ExternalLoginService;
import io.specferry.apps.server.auth.InstanceAdminGuard;
import io.specferry.apps.server.auth.external.CustomHttpConfig;
import io.specferry.apps.server.auth.external.LoginProviderService;
import io.specferry.apps.server.auth.external.ProvisionConfig;
import io.specferry.apps.server.security.SecurityConfig;
import io.specferry.apps.server.service.LoginProviderConflictException;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.web.TraceIdConfig;
import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP 契约：登录方式管理入口（docs/25 §4.3）。覆盖列表契约（不回 secret、只回 secretSet、带绑定数）、
 * 创建 201、启停、绑定账号删除 409、配置非法 422、非管理员 403 与匿名 401。service 层 mock，不依赖数据库。
 */
@WebMvcTest(AdminLoginProviderController.class)
@Import({SecurityConfig.class, TraceIdConfig.class, GlobalExceptionHandler.class})
class LoginProviderAdminApiSliceTest {

    private static final String PROVIDER_ID = ObjectId.newId().value();

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private LoginProviderService providers;

    @MockitoBean
    private ExternalLoginService externalLogins;

    @MockitoBean
    private InstanceAdminGuard guard;

    @MockitoBean
    private AuthAuditRecorder auditRecorder;

    /** 会话主体是 AuthenticatedUser（与真实登录一致），鉴权走 InstanceAdminGuard。 */
    private static RequestPostProcessor admin() {
        AuthenticatedUser user = new AuthenticatedUser(ObjectId.newId(), "admin", "Admin");
        return SecurityMockMvcRequestPostProcessors.authentication(
                new UsernamePasswordAuthenticationToken(user, null, List.of()));
    }

    private static LoginProviderService.ProviderView view(boolean secretSet) {
        return new LoginProviderService.ProviderView(PROVIDER_ID, "corp", "CUSTOM_HTTP", "企业账号", true, "PAGE",
                new ProvisionConfig(Boolean.TRUE, Boolean.TRUE, "order-platform", "member", "developer"),
                3, null, secretSet);
    }

    @Test
    void listIsUnauthorizedWithoutSession() throws Exception {
        mvc.perform(get(AdminLoginProviderController.PATH_ADMIN_LOGIN_PROVIDERS))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED));
    }

    @Test
    void listRejectsNonAdminWith403() throws Exception {
        doThrow(new AccessDeniedException("没有执行该操作的权限")).when(guard).require(any(ObjectId.class));
        mvc.perform(get(AdminLoginProviderController.PATH_ADMIN_LOGIN_PROVIDERS).with(admin()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ApiError.FORBIDDEN));
    }

    @Test
    void listReturnsContractFieldsWithoutSecret() throws Exception {
        when(providers.list()).thenReturn(List.of(view(true)));
        mvc.perform(get(AdminLoginProviderController.PATH_ADMIN_LOGIN_PROVIDERS).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(PROVIDER_ID))
                .andExpect(jsonPath("$[0].code").value("corp"))
                .andExpect(jsonPath("$[0].kind").value("CUSTOM_HTTP"))
                .andExpect(jsonPath("$[0].displayName").value("企业账号"))
                .andExpect(jsonPath("$[0].enabled").value(true))
                .andExpect(jsonPath("$[0].managedBy").value("PAGE"))
                .andExpect(jsonPath("$[0].provision.autoCreate").value(true))
                .andExpect(jsonPath("$[0].provision.joinSpace").value("order-platform"))
                .andExpect(jsonPath("$[0].provision.spaceRole").value("member"))
                .andExpect(jsonPath("$[0].provision.projectRole").value("developer"))
                .andExpect(jsonPath("$[0].provision.syncProfile").value(true))
                .andExpect(jsonPath("$[0].users").value(3))
                .andExpect(jsonPath("$[0].secretSet").value(true))
                // 密钥只回「已设置」，密文与明文不出现（docs/25 §4.5）
                .andExpect(jsonPath("$[0].secret").doesNotExist())
                .andExpect(jsonPath("$[0].secretEnc").doesNotExist());
    }

    @Test
    void createDelegatesToServiceAndReturns201() throws Exception {
        when(providers.create(any(LoginProviderService.CreateRequest.class), any(ObjectId.class)))
                .thenReturn(view(false));
        mvc.perform(post(AdminLoginProviderController.PATH_ADMIN_LOGIN_PROVIDERS).with(admin()).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"corp\",\"kind\":\"CUSTOM_HTTP\",\"displayName\":\"企业账号\","
                                + "\"config\":{},\"provision\":{\"autoCreate\":true}}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.secretSet").value(false));
    }

    @Test
    void updateDelegatesToService() throws Exception {
        when(providers.update(eq(ObjectId.of(PROVIDER_ID)),
                any(LoginProviderService.UpdateRequest.class), any(ObjectId.class))).thenReturn(view(false));
        mvc.perform(put(AdminLoginProviderController.PATH_ADMIN_LOGIN_PROVIDER, PROVIDER_ID)
                        .with(admin()).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"kind\":\"CUSTOM_HTTP\",\"displayName\":\"新名字\",\"config\":{}}"))
                .andExpect(status().isOk());
    }

    @Test
    void changeStateDelegatesToService() throws Exception {
        mvc.perform(put(AdminLoginProviderController.PATH_ADMIN_LOGIN_PROVIDER_STATE, PROVIDER_ID)
                        .with(admin()).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));
        verify(providers).changeState(eq(ObjectId.of(PROVIDER_ID)), eq(false), any(ObjectId.class));
    }

    @Test
    void deleteWithBoundUsersIs409() throws Exception {
        // 已有账号用这种方式登录过：拒绝删除，只能停用（docs/25 §4.4）
        doThrow(new LoginProviderConflictException("已有 3 个账号用这种方式登录过，只能停用"))
                .when(providers).delete(eq(ObjectId.of(PROVIDER_ID)), any(ObjectId.class));
        mvc.perform(delete(AdminLoginProviderController.PATH_ADMIN_LOGIN_PROVIDER, PROVIDER_ID)
                        .with(admin()).with(csrf()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.LOGIN_PROVIDER_CONFLICT));
    }

    @Test
    void duplicateCodeOnCreateIs409() throws Exception {
        when(providers.create(any(LoginProviderService.CreateRequest.class), any(ObjectId.class)))
                .thenThrow(new LoginProviderConflictException("标识 corp 已存在"));
        mvc.perform(post(AdminLoginProviderController.PATH_ADMIN_LOGIN_PROVIDERS).with(admin()).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"corp\",\"kind\":\"CUSTOM_HTTP\",\"displayName\":\"企业账号\","
                                + "\"config\":{}}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.LOGIN_PROVIDER_CONFLICT));
    }

    @Test
    void invalidConfigOnCreateIs422WithField() throws Exception {
        when(providers.create(any(LoginProviderService.CreateRequest.class), any(ObjectId.class)))
                .thenThrow(new ChangeValidationException("config.login.url", "只允许 http 和 https 地址"));
        mvc.perform(post(AdminLoginProviderController.PATH_ADMIN_LOGIN_PROVIDERS).with(admin()).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"corp\",\"kind\":\"CUSTOM_HTTP\",\"displayName\":\"企业账号\","
                                + "\"config\":{}}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("config.login.url"));
    }

    @Test
    void capabilitiesReturnRenderOptions() throws Exception {
        when(providers.capabilities()).thenReturn(new LoginProviderService.Capabilities(
                List.of(CustomHttpConfig.KIND, io.specferry.apps.server.auth.external.OidcConfig.KIND),
                List.of(CustomHttpConfig.ValueFrom.values()),
                List.of(CustomHttpConfig.TokenIn.values()),
                List.of("JSON", "FORM")));
        mvc.perform(get(AdminLoginProviderController.PATH_ADMIN_LOGIN_PROVIDER_CAPABILITIES).with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kinds[0]").value("CUSTOM_HTTP"))
                .andExpect(jsonPath("$.fieldSources[0]").value("USERNAME"))
                .andExpect(jsonPath("$.tokenPlacements[0]").value("HEADER"))
                .andExpect(jsonPath("$.contentTypes[0]").value("JSON"));
    }

    @Test
    void testConnectionReturnsOutcomeWithoutTokens() throws Exception {
        when(externalLogins.test(eq("CUSTOM_HTTP"), any(), any(), any(), any()))
                .thenReturn(new ExternalLoginService.TestOutcome(true,
                        List.of(new ExternalLoginService.TestStep("登录接口", 12, 200),
                                new ExternalLoginService.TestStep("用户信息接口", 8, 200)),
                        "u1001", "张三", "zhang@example.com", null));
        mvc.perform(post(AdminLoginProviderController.PATH_ADMIN_LOGIN_PROVIDER_TEST)
                        .with(admin()).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"kind\":\"CUSTOM_HTTP\",\"config\":{},\"username\":\"alice\","
                                + "\"password\":\"pw\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.subject").value("u1001"))
                .andExpect(jsonPath("$.steps[0].label").value("登录接口"))
                .andExpect(jsonPath("$.steps[0].status").value(200))
                // 令牌不回显（docs/25 §4.4）
                .andExpect(jsonPath("$.token").doesNotExist());
    }
}
