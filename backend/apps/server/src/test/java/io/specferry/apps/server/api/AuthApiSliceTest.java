package io.specferry.apps.server.api;

import io.specferry.apps.server.auth.AuthService;
import io.specferry.apps.server.auth.AuthController;
import io.specferry.apps.server.auth.AuthSessionRegistry;
import io.specferry.apps.server.auth.AuthenticatedUser;
import io.specferry.apps.server.auth.BootstrapAlreadyDoneException;
import io.specferry.apps.server.auth.BootstrapCodeInvalidException;
import io.specferry.apps.server.auth.BootstrapRequestException;
import io.specferry.apps.server.auth.BootstrapService;
import io.specferry.apps.server.auth.ProfileService;
import io.specferry.apps.server.auth.TooManyAttemptsException;
import io.specferry.apps.server.security.SecurityConfig;
import io.specferry.apps.server.web.TraceIdConfig;
import io.specferry.apps.server.web.TraceIdFilter;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.AuthenticationFailed;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP 契约：认证入口（docs/04 §1、§3）。覆盖登录成功建会话、凭据无效 401、限速 429、
 * me 401/200、引导码兑换与重复兑换 409、密码策略 422。service 层 mock，不依赖数据库。
 * login/bootstrap 免 CSRF（匿名可访问）也在用例中隐式验证。
 */
@WebMvcTest(AuthController.class)
@Import({SecurityConfig.class, TraceIdConfig.class, GlobalExceptionHandler.class,
        io.specferry.apps.server.auth.SessionService.class})
@org.springframework.test.context.TestPropertySource(properties = "specferry.auth.legacy-bootstrap=true")
class AuthApiSliceTest {

    private static final String USER_ID = ObjectId.newId().value();
    private static final String PASSWORD = "correct-horse-12";

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private AuthService authService;

    @MockitoBean
    private ProfileService profiles;

    @BeforeEach
    void currentProfile() {
        when(profiles.current(new AuthenticatedUser(ObjectId.of(USER_ID), "alice", "Alice")))
                .thenReturn(new ProfileService.Profile(USER_ID, "alice", "Alice", null, "portrait", false, false));
    }

    @MockitoBean
    private BootstrapService bootstrapService;

    @Autowired
    private AuthSessionRegistry sessionRegistry;

    @Test
    void loginWithoutCsrfDelegatesToServiceAndCreatesSession() throws Exception {
        // login 免 CSRF 且匿名可访问（docs/04 §3）
        when(authService.login(eq("alice"), eq(PASSWORD), anyString()))
                .thenReturn(new AuthService.LoginResult(ObjectId.of(USER_ID), "alice", "Alice", false));

        MvcResult result = mvc.perform(post(AuthController.PATH_LOGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(USER_ID))
                .andExpect(jsonPath("$.username").value("alice"))
                .andExpect(jsonPath("$.displayName").value("Alice"))
                .andReturn();

        // SessionCreationPolicy.IF_REQUIRED：登录成功即建立会话并持久化 SecurityContext
        assertThat(result.getRequest().getSession(false)).isNotNull();
    }

    @Test
    void loginRotatesExistingSessionId() throws Exception {
        when(authService.login(eq("alice"), eq(PASSWORD), anyString()))
                .thenReturn(new AuthService.LoginResult(ObjectId.of(USER_ID), "alice", "Alice", false));
        MockHttpSession existing = (MockHttpSession) new org.springframework.mock.web.MockHttpServletRequest()
                .getSession(true);
        String oldSessionId = existing.getId();

        MvcResult result = mvc.perform(post(AuthController.PATH_LOGIN)
                        .session(existing)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn();

        HttpSession rotated = result.getRequest().getSession(false);
        // 会话固定防护：登录前后 sessionId 不同，旧会话立即失效
        assertThat(rotated).isNotNull();
        assertThat(rotated.getId()).isNotEqualTo(oldSessionId);
        assertThat(existing.isInvalid()).isTrue();
    }

    @Test
    void revokedSessionIsRejectedWith401() throws Exception {
        when(authService.login(eq("alice"), eq(PASSWORD), anyString()))
                .thenReturn(new AuthService.LoginResult(ObjectId.of(USER_ID), "alice", "Alice", false));
        MvcResult login = mvc.perform(post(AuthController.PATH_LOGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        MockHttpSession session = (MockHttpSession) login.getRequest().getSession(false);
        assertThat(session).isNotNull();

        // 会话有效时 me 返回当前用户
        mvc.perform(get(AuthController.PATH_ME).session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(USER_ID));

        // 撤销用户全部会话后，旧 Cookie 再访问业务接口 → 401
        sessionRegistry.revokeUser(ObjectId.of(USER_ID));
        mvc.perform(get(AuthController.PATH_ME).session(session))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType(MediaType.parseMediaType("application/json;charset=UTF-8")))
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED));
    }

    @Test
    void loginPassesRemoteAddrAsClientIpAndIgnoresRawForwardedHeader() throws Exception {
        when(authService.login(eq("alice"), eq(PASSWORD), eq("203.0.113.7")))
                .thenReturn(new AuthService.LoginResult(ObjectId.of(USER_ID), "alice", "Alice", false));

        mvc.perform(post(AuthController.PATH_LOGIN)
                        .with(request -> {
                            request.setRemoteAddr("203.0.113.7");
                            return request;
                        })
                        .header("X-Forwarded-For", "198.51.100.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void invalidCredentialsReturn401WithoutDistinguishingReasons() throws Exception {
        // docs/04 §3：对外统一「凭据无效」，具体原因只进审计
        when(authService.login(eq("alice"), eq(PASSWORD), anyString()))
                .thenThrow(new AuthenticationFailed("AUTH_BAD_PASSWORD"));

        mvc.perform(post(AuthController.PATH_LOGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType(MediaType.parseMediaType("application/json;charset=UTF-8")))
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED));
    }

    @Test
    void lockedUsernameReturns429TooManyAttempts() throws Exception {
        when(authService.login(eq("alice"), eq(PASSWORD), anyString()))
                .thenThrow(new TooManyAttemptsException("登录尝试过于频繁，请稍后再试"));

        mvc.perform(post(AuthController.PATH_LOGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(ApiError.TOO_MANY_ATTEMPTS));
    }

    @Test
    void malformedLoginBodyReturns422() throws Exception {
        mvc.perform(post(AuthController.PATH_LOGIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("password"));
    }

    @Test
    void updatingProfileRequiresLoginAndCsrfAndValidatesFields() throws Exception {
        var user = new AuthenticatedUser(ObjectId.of(USER_ID), "alice", "Alice");
        var auth = SecurityMockMvcRequestPostProcessors.authentication(
                new UsernamePasswordAuthenticationToken(user, null, List.of()));
        var input = new ProfileService.Update(USER_ID, "小舟", "alice@example.com", "teal");
        String body = """
                {"expectedUserId":"%s","displayName":"  小舟  ","email":"alice@example.com","avatar":"teal"}
                """.formatted(USER_ID);
        mvc.perform(put(AuthController.PATH_PROFILE).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(put(AuthController.PATH_PROFILE).with(auth).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        for (String invalid : List.of(body.replace("小舟", ""), body.replace("alice@example.com", "invalid"),
                body.replace("teal", "unknown"))) {
            mvc.perform(put(AuthController.PATH_PROFILE).with(auth).with(csrf())
                            .contentType(MediaType.APPLICATION_JSON).content(invalid))
                    .andExpect(status().isUnprocessableEntity());
        }
        when(profiles.update(user, input))
                .thenReturn(new ProfileService.Profile(USER_ID, "alice", "小舟", input.email(), input.avatar(), false, false));
        mvc.perform(put(AuthController.PATH_PROFILE).with(auth).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("alice"))
                .andExpect(jsonPath("$.displayName").value("小舟"))
                .andExpect(jsonPath("$.avatar").value("teal"));
    }

    @Test
    void meWithoutSessionIs401() throws Exception {
        mvc.perform(get(AuthController.PATH_ME))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType(MediaType.parseMediaType("application/json;charset=UTF-8")))
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED));
    }

    @Test
    void meReturnsAuthenticatedUser() throws Exception {
        AuthenticatedUser user = new AuthenticatedUser(ObjectId.of(USER_ID), "alice", "Alice");
        UsernamePasswordAuthenticationToken token =
                new UsernamePasswordAuthenticationToken(user, null, List.of());

        mvc.perform(get(AuthController.PATH_ME).with(SecurityMockMvcRequestPostProcessors.authentication(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(USER_ID))
                .andExpect(jsonPath("$.username").value("alice"))
                .andExpect(jsonPath("$.displayName").value("Alice"));
    }

    @Test
    void bootstrapDelegatesToService() throws Exception {
        when(bootstrapService.redeem(org.mockito.ArgumentMatchers.any(BootstrapService.BootstrapCommand.class)))
                .thenReturn(new BootstrapService.BootstrapResult(ObjectId.of(USER_ID), "root", "Root",
                        ObjectId.newId()));

        mvc.perform(post(AuthController.PATH_BOOTSTRAP)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + "c".repeat(32) + "\",\"username\":\"root\","
                                + "\"password\":\"" + PASSWORD + "\",\"displayName\":\"Root\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("root"));
    }

    @Test
    void bootstrapAfterInitializationIs409() throws Exception {
        when(bootstrapService.redeem(org.mockito.ArgumentMatchers.any(BootstrapService.BootstrapCommand.class)))
                .thenThrow(new BootstrapAlreadyDoneException("实例已完成初始化"));

        mvc.perform(post(AuthController.PATH_BOOTSTRAP)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + "c".repeat(32) + "\",\"username\":\"root\","
                                + "\"password\":\"" + PASSWORD + "\",\"displayName\":\"Root\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.BOOTSTRAP_ALREADY_DONE));
    }

    @Test
    void invalidBootstrapCodeIs401() throws Exception {
        when(bootstrapService.redeem(org.mockito.ArgumentMatchers.any(BootstrapService.BootstrapCommand.class)))
                .thenThrow(new BootstrapCodeInvalidException("引导码无效、已过期或已使用"));

        mvc.perform(post(AuthController.PATH_BOOTSTRAP)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + "c".repeat(32) + "\",\"username\":\"root\","
                                + "\"password\":\"123\",\"displayName\":\"Root\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED));
    }

    @Test
    void takenUsernameOnBootstrapIs422WithField() throws Exception {
        when(bootstrapService.redeem(org.mockito.ArgumentMatchers.any(BootstrapService.BootstrapCommand.class)))
                .thenThrow(new BootstrapRequestException("username", "登录名已存在"));

        mvc.perform(post(AuthController.PATH_BOOTSTRAP)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + "c".repeat(32) + "\",\"username\":\"root\","
                                + "\"password\":\"" + PASSWORD + "\",\"displayName\":\"Root\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("username"));
    }

    @Test
    void shortPasswordOnBootstrapIs422() throws Exception {
        mvc.perform(post(AuthController.PATH_BOOTSTRAP)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + "c".repeat(32) + "\",\"username\":\"root\","
                                + "\"password\":\"12\",\"displayName\":\"Root\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("password"));
    }

    @Test
    void otherEndpointsStillRequireCsrf() throws Exception {
        // logout 不在免 CSRF 白名单，缺令牌 → 403，且被 CSRF 前置拒绝时仍带追踪号
        mvc.perform(post(AuthController.PATH_LOGOUT))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(ApiError.FORBIDDEN))
                .andExpect(jsonPath("$.traceId").isNotEmpty())
                .andExpect(header().exists(TraceIdFilter.HEADER));
    }
}
