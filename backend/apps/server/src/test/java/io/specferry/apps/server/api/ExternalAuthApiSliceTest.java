package io.specferry.apps.server.api;

import io.specferry.apps.server.auth.AuthSessionRegistry;
import io.specferry.apps.server.auth.SessionService;
import io.specferry.apps.server.auth.external.ExternalLoginService;
import io.specferry.apps.server.security.SecurityConfig;
import io.specferry.apps.server.web.TraceIdConfig;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.AuthenticationFailed;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP 契约：第三方登录入口（docs/25 §4.3）。覆盖登录成功建会话（与 /auth/login 同形态）、失败统一
 * 401、免 CSRF、CUSTOM_HTTP 的 start 404 与 OIDC 回调失败 302 回登录页。service 层 mock（成功路径
 * 经真实 {@link SessionService} 建会话），不依赖数据库。
 */
@WebMvcTest(ExternalAuthController.class)
@Import({SecurityConfig.class, TraceIdConfig.class, GlobalExceptionHandler.class, SessionService.class})
class ExternalAuthApiSliceTest {

    private static final String USER_ID = ObjectId.newId().value();

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private ExternalLoginService externalLogins;

    @Autowired
    private AuthSessionRegistry sessionRegistry;

    @Autowired
    private SessionService sessions;

    /** mock 服务成功时经真实 SessionService 建会话（与生产同一套）。 */
    private ExternalLoginService.LoginResult result(HttpServletRequest request, HttpServletResponse response) {
        sessions.establish(request, response, ObjectId.of(USER_ID), "u1001", "张三", false);
        return new ExternalLoginService.LoginResult(ObjectId.of(USER_ID), "u1001", "张三", false);
    }

    @Test
    void providerLoginWithoutCsrfCreatesSessionAndReturnsMeResponse() throws Exception {
        when(externalLogins.loginByPassword(eq("corp"), eq("alice"), eq("pw"), any(),
                any(HttpServletRequest.class), any(HttpServletResponse.class)))
                .thenAnswer(inv -> result(inv.getArgument(4), inv.getArgument(5)));

        MvcResult result = mvc.perform(post("/api/v1/auth/providers/corp/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"pw\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(USER_ID))
                .andExpect(jsonPath("$.username").value("u1001"))
                .andExpect(jsonPath("$.displayName").value("张三"))
                .andReturn();

        // 会话建立与本地登录同一套：登录成功即有会话
        assertThat(result.getRequest().getSession(false)).isNotNull();
    }

    @Test
    void providerLoginRotatesExistingSessionId() throws Exception {
        when(externalLogins.loginByPassword(eq("corp"), eq("alice"), eq("pw"), any(),
                any(HttpServletRequest.class), any(HttpServletResponse.class)))
                .thenAnswer(inv -> result(inv.getArgument(4), inv.getArgument(5)));
        MockHttpSession existing = (MockHttpSession) new org.springframework.mock.web.MockHttpServletRequest()
                .getSession(true);
        String oldSessionId = existing.getId();

        MvcResult result = mvc.perform(post("/api/v1/auth/providers/corp/login")
                        .session(existing)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"pw\"}"))
                .andExpect(status().isOk())
                .andReturn();

        // 会话固定防护：登录前后 sessionId 不同（docs/25 §4.4 复用 SessionService）
        assertThat(result.getRequest().getSession(false)).isNotNull();
        assertThat(result.getRequest().getSession(false).getId()).isNotEqualTo(oldSessionId);
        assertThat(existing.isInvalid()).isTrue();
    }

    @Test
    void providerLoginFailureIsUnified401() throws Exception {
        // 对方拒绝：对外统一 401 UNAUTHENTICATED，不区分原因（docs/25 §4.5）
        when(externalLogins.loginByPassword(eq("corp"), eq("alice"), eq("pw"), any(),
                any(HttpServletRequest.class), any(HttpServletResponse.class)))
                .thenThrow(new AuthenticationFailed("AUTH_EXTERNAL_REJECTED"));

        mvc.perform(post("/api/v1/auth/providers/corp/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"pw\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType(MediaType.parseMediaType("application/json;charset=UTF-8")))
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED));
    }

    @Test
    void providerLoginWithoutCsrfTokenStillAccepted() throws Exception {
        // 免 CSRF（docs/25 §4.3）：显式断言携带已撤销的旧会话也能重新登录
        when(externalLogins.loginByPassword(eq("corp"), eq("alice"), eq("pw"), any(),
                any(HttpServletRequest.class), any(HttpServletResponse.class)))
                .thenAnswer(inv -> result(inv.getArgument(4), inv.getArgument(5)));
        MockHttpSession expired = (MockHttpSession) new org.springframework.mock.web.MockHttpServletRequest()
                .getSession(true);
        sessionRegistry.revokeUser(ObjectId.of(USER_ID));

        mvc.perform(post("/api/v1/auth/providers/corp/login").session(expired)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"pw\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void providerLoginValidatesBody() throws Exception {
        mvc.perform(post("/api/v1/auth/providers/corp/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("password"));
    }

    @Test
    void startForCustomHttpKindIs404() throws Exception {
        // CUSTOM_HTTP 类型没有授权跳转：start 返回 404（docs/25 §4.3）
        when(externalLogins.startOidc(eq("corp"), any(HttpServletRequest.class))).thenReturn(Optional.empty());
        mvc.perform(get("/api/v1/auth/providers/corp/start"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ApiError.NOT_FOUND));
    }

    @Test
    void oidcStartRedirectsToAuthorizeEndpointWithStateCookie() throws Exception {
        var cookie = org.springframework.http.ResponseCookie.from("specferry.oidc.corp", "st-1")
                .httpOnly(true).sameSite("Lax").maxAge(java.time.Duration.ofMinutes(10)).path("/").build();
        when(externalLogins.startOidc(eq("sso"), any(HttpServletRequest.class)))
                .thenReturn(Optional.of(new ExternalLoginService.OidcStart("https://sso.example.com/authorize?x=1",
                        cookie)));

        MvcResult result = mvc.perform(get("/api/v1/auth/providers/sso/start"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "https://sso.example.com/authorize?x=1"))
                .andReturn();
        // state Cookie：HttpOnly、SameSite=Lax、10 分钟（docs/25 §3.3）
        assertThat(result.getResponse().getHeaders("Set-Cookie"))
                .anySatisfy(value -> assertThat(value)
                        .contains("specferry.oidc.corp=st-1")
                        .contains("HttpOnly").contains("SameSite=Lax").contains("Max-Age=600"));
    }

    @Test
    void oidcCallbackFailureRedirectsToLoginPageWithError() throws Exception {
        when(externalLogins.completeOidc(eq("sso"), any(), any(), any(), any(),
                any(HttpServletRequest.class), any(HttpServletResponse.class)))
                .thenThrow(new AuthenticationFailed("AUTH_EXTERNAL_REJECTED"));

        MvcResult result = mvc.perform(get("/api/v1/auth/providers/sso/callback")
                        .param("code", "ac-1").param("state", "st-1"))
                .andExpect(status().isFound())
                .andReturn();
        // 失败 302 到登录页带 error 参数（docs/25 §4.3）
        assertThat(result.getResponse().getHeader("Location")).contains("/login?error=external_login_failed");
    }

    @Test
    void oidcCallbackSuccessEstablishesSessionAndRedirectsToWorkbench() throws Exception {
        when(externalLogins.completeOidc(eq("sso"), eq("ac-1"), eq("st-1"), eq("st-1"), any(),
                any(HttpServletRequest.class), any(HttpServletResponse.class)))
                .thenAnswer(inv -> result(inv.getArgument(5), inv.getArgument(6)));

        MvcResult result = mvc.perform(get("/api/v1/auth/providers/sso/callback")
                        .param("code", "ac-1").param("state", "st-1")
                        // state Cookie 由浏览器在顶层跳转时带回（docs/25 §3.3）
                        .cookie(new jakarta.servlet.http.Cookie("specferry.oidc.sso", "st-1")))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "/"))
                .andReturn();
        // 成功 302 回工作台、建立会话；state 一次性立即失效（docs/25 §4.4）
        assertThat(result.getRequest().getSession(false)).isNotNull();
        assertThat(result.getResponse().getHeaders("Set-Cookie"))
                .anySatisfy(value -> assertThat(value).contains("specferry.oidc.sso=").contains("Max-Age=0"));
    }
}
