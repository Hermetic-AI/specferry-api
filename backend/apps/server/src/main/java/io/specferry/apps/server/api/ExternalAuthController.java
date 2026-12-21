package io.specferry.apps.server.api;

import io.specferry.apps.server.auth.AuthController;
import io.specferry.apps.server.auth.external.ExternalLoginService;
import io.specferry.apps.server.auth.external.OidcConnector;
import io.specferry.core.policy.AuthenticationFailed;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Objects;

/**
 * 第三方登录入口（docs/25 §4.3）：匿名的登录方式登录、OIDC 授权跳转与回调。免 CSRF 与匿名放行由
 * {@code SecurityConfig} 配置；会话由 {@code ExternalLoginService} 经 {@code SessionService} 建立，
 * 成功响应与 {@code /auth/login} 同为 {@code MeResponse} 形态。
 *
 * <p>失败对外统一 401「登录失败」（原因码只进审计）；OIDC 回调失败 302 回登录页带 error 参数。
 */
@RestController
public class ExternalAuthController {

    public static final String PATH_PROVIDER_LOGIN = "/api/v1/auth/providers/{code}/login";
    public static final String PATH_PROVIDER_START = "/api/v1/auth/providers/{code}/start";
    public static final String PATH_PROVIDER_CALLBACK = "/api/v1/auth/providers/{code}/callback";

    private final ExternalLoginService externalLogins;

    /** 工作台与登录页路径（OIDC 回调跳转用；publicUrl 为空时跳本域相对路径）。 */
    private final String publicUrl;

    private final String workbenchPath;

    private final String loginPath;

    public ExternalAuthController(ExternalLoginService externalLogins,
            @Value("${specferry.public-url:}") String publicUrl,
            @Value("${specferry.auth.external.workbench-path:/}") String workbenchPath,
            @Value("${specferry.auth.external.login-path:/login}") String loginPath) {
        this.externalLogins = Objects.requireNonNull(externalLogins, "externalLogins must not be null");
        this.publicUrl = publicUrl == null ? "" : publicUrl.trim();
        this.workbenchPath = workbenchPath == null ? "/" : workbenchPath;
        this.loginPath = loginPath == null ? "/login" : loginPath;
    }

    /**
     * 自定义登录接口登录（docs/25 §4.4）：成功返回与 /auth/login 相同形态的响应并建立会话。
     *
     * @param code     登录方式标识（路径）
     * @param request  对方系统的账号与密码
     * @param httpRequest  当前请求
     * @param httpResponse 当前响应
     * @return 当前用户信息
     */
    @PostMapping(PATH_PROVIDER_LOGIN)
    public AuthController.MeResponse login(@PathVariable String code,
            @Valid @RequestBody ExternalLoginRequestDto request,
            HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        ExternalLoginService.LoginResult result = externalLogins.loginByPassword(
                code, request.username().trim(), request.password(), httpRequest.getRemoteAddr(),
                httpRequest, httpResponse);
        return new AuthController.MeResponse(result.userId().value(), result.displayName(), result.username());
    }

    /**
     * OIDC：302 到对方授权页；登录方式不存在、已停用或不是 OIDC 时 404。
     *
     * @param code     登录方式标识（路径）
     * @param httpRequest 当前请求（拼回调地址）
     * @param httpResponse 当前响应（下发一次性 state Cookie）
     * @throws NoHandlerFoundException 登录方式不可用或类型不是 OIDC
     */
    @GetMapping(PATH_PROVIDER_START)
    public void start(@PathVariable String code, HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) throws NoHandlerFoundException, java.io.IOException {
        var start = externalLogins.startOidc(code, httpRequest)
                .orElseThrow(() -> new NoHandlerFoundException("GET", "/api/v1/auth/providers/" + code + "/start",
                        new HttpHeaders()));
        httpResponse.addHeader(HttpHeaders.SET_COOKIE, start.stateCookie().toString());
        httpResponse.setHeader(HttpHeaders.LOCATION, start.authorizeUrl());
        httpResponse.setStatus(HttpStatus.FOUND.value());
    }

    /**
     * OIDC 回调：换令牌 → 登录 → 302 回工作台；任何失败 302 到登录页带 error 参数（对外统一）。
     *
     * @param code 登录方式标识（路径）
     */
    @GetMapping(PATH_PROVIDER_CALLBACK)
    public void callback(@PathVariable String code,
            @org.springframework.web.bind.annotation.RequestParam(name = "code", required = false) String authorizationCode,
            @org.springframework.web.bind.annotation.RequestParam(name = "state", required = false) String state,
            HttpServletRequest httpRequest, HttpServletResponse httpResponse) throws java.io.IOException {
        try {
            String stateCookieValue = stateCookieValue(httpRequest, code);
            externalLogins.completeOidc(code, authorizationCode, state, stateCookieValue,
                    httpRequest.getRemoteAddr(), httpRequest, httpResponse);
            redirect(httpResponse, workbenchPath);
        } catch (AuthenticationFailed failed) {
            redirect(httpResponse, UriComponentsBuilder.fromPath(loginPath)
                    .queryParam("error", "external_login_failed").toUriString());
        } finally {
            // state 一次性：无论成败立即失效
            expireStateCookie(httpResponse, code);
        }
    }

    private static String stateCookieValue(HttpServletRequest request, String code) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (OidcConnector.stateCookieName(code).equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    private void redirect(HttpServletResponse response, String location) throws java.io.IOException {
        String target = publicUrl.isEmpty() ? location : publicUrl + location;
        response.setHeader(HttpHeaders.LOCATION, target);
        response.setStatus(HttpStatus.FOUND.value());
    }

    private static void expireStateCookie(HttpServletResponse response, String code) {
        response.addHeader(HttpHeaders.SET_COOKIE, OidcConnector.stateCookieName(code) + "=; Max-Age=0; Path=/;"
                + " HttpOnly; SameSite=Lax");
    }

    /** 第三方账号密码登录入参（docs/25 §4.4），形态与 /auth/login 一致。 */
    public record ExternalLoginRequestDto(
            @NotBlank(message = "username 不能为空") String username,
            @NotBlank(message = "password 不能为空") String password) {
    }
}
