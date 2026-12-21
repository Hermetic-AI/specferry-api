package io.specferry.apps.server.auth;

import io.specferry.core.policy.AuthenticationFailed;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;

/**
 * 认证入口（docs/04 §1、§3）：引导码兑换、登录、当前用户、登出。
 *
 * <p>登录成功后轮换会话 ID（旧会话失效，防会话固定），把 {@link AuthenticatedUser} 写入新
 * {@code HttpSession}（IF_REQUIRED），并记录登录时间/最近访问时间供 {@code SessionLifecycleFilter}
 * 做空闲与绝对超时判定；Cookie 由 servlet 容器按 {@code application.yml} 下发 HttpOnly + SameSite
 * 会话 Cookie（同站 BFF 形态）。{@code login}/{@code bootstrap} 免 CSRF 且匿名可访问，由
 * {@code SecurityConfig} 配置。
 */
@RestController
public class AuthController {

    public static final String PATH_BOOTSTRAP = "/api/v1/auth/bootstrap";
    public static final String PATH_LOGIN = "/api/v1/auth/login";
    public static final String PATH_ME = "/api/v1/auth/me";
    public static final String PATH_PROFILE = "/api/v1/auth/profile";
    public static final String PATH_PASSWORD = "/api/v1/auth/password";
    public static final String PATH_LOGOUT = "/api/v1/auth/logout";

    private final ObjectProvider<AuthService> authService;
    private final ObjectProvider<ProfileService> profiles;

    private final ObjectProvider<BootstrapService> bootstrapService;

    private final AuthSessionRegistry sessionRegistry;

    private final ObjectProvider<PasswordService> passwords;

    /** 会话建立（docs/25 §4.2 抽取）：登录成功轮换会话、写安全上下文、登记会话，第三方登录复用。 */
    private final ObjectProvider<SessionService> sessions;

    public AuthController(ObjectProvider<AuthService> authService, ObjectProvider<BootstrapService> bootstrapService,
            AuthSessionRegistry sessionRegistry, ObjectProvider<ProfileService> profiles,
            ObjectProvider<PasswordService> passwords, ObjectProvider<SessionService> sessions) {
        this.authService = authService;
        this.profiles = profiles;
        this.bootstrapService = bootstrapService;
        this.sessionRegistry = Objects.requireNonNull(sessionRegistry, "sessionRegistry must not be null");
        this.passwords = passwords;
        this.sessions = sessions;
    }

    /**
     * 兑换一次性引导码，创建实例管理员与默认空间。
     *
     * @param request 兑换请求
     * @return 创建的管理员与默认空间
     */
    @org.springframework.beans.factory.annotation.Value("${specferry.auth.legacy-bootstrap:false}")
    private boolean legacyBootstrap;

    public static final String PATH_REGISTER = "/api/v1/auth/register";

    @PostMapping(PATH_REGISTER)
    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.CREATED)
    public void register(@Valid @RequestBody LoginRequestDto request) {
        bootstrapService.getObject().register(request.username().trim(), request.password());
    }

    @PostMapping(PATH_BOOTSTRAP)
    public MeResponse bootstrap(@Valid @RequestBody BootstrapRequestDto request) {
        if (!legacyBootstrap) {
            throw new BootstrapAlreadyDoneException("已启用默认管理员，请直接登录");
        }
        BootstrapService service = bootstrapService.getIfAvailable();
        if (service == null) {
            throw new IllegalStateException("引导服务未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        BootstrapService.BootstrapResult result = service.redeem(new BootstrapService.BootstrapCommand(
                request.code(), request.username(), request.password(), request.displayName()));
        return new MeResponse(result.userId().value(), result.displayName(), result.username());
    }

    /**
     * 登录：校验通过后建立会话，下发 HttpOnly 会话 Cookie。
     *
     * @param request  登录请求
     * @param httpRequest  当前请求
     * @param httpResponse 当前响应
     * @return 当前用户信息
     */
    @PostMapping(PATH_LOGIN)
    public MeResponse login(@Valid @RequestBody LoginRequestDto request,
            HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        AuthService service = authService.getIfAvailable();
        if (service == null) {
            throw new IllegalStateException("身份服务未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        // 不信任原始转发头：容器在 forward-headers-strategy 配置后才会改写 remoteAddr
        String clientIp = httpRequest.getRemoteAddr();
        AuthService.LoginResult result = service.login(request.username(), request.password(), clientIp);
        // 会话建立（轮换、写安全上下文、登记）委托给 SessionService（docs/25 §4.2 抽取）
        AuthenticatedUser user = sessions.getObject().establish(httpRequest, httpResponse,
                result.userId(), result.username(), result.displayName(), result.mustChangePassword());
        return new MeResponse(user.userId().value(), user.displayName(), user.username());
    }

    /**
     * 当前登录用户。
     *
     * @param authentication 已认证主体（匿名请求在安全链就被 401 拒绝）
     * @return 当前用户信息
     */
    @GetMapping(PATH_ME)
    public ProfileService.Profile me(Authentication authentication) {
        return profiles.getObject().current(principal(authentication));
    }

    @PutMapping(PATH_PROFILE)
    public ProfileService.Profile updateProfile(Authentication authentication,
            @Valid @RequestBody ProfileService.Update input) {
        return profiles.getObject().update(principal(authentication), input);
    }

    /**
     * 本人改密（docs/24 §4.4）。成功后清除首登标记，并撤销该用户除当前会话外的全部会话。
     *
     * @param request      当前密码与新密码
     * @param authentication 已认证主体
     * @param httpRequest  当前请求（用于定位当前会话）
     * @return 改密后的当前用户信息
     */
    @PutMapping(PATH_PASSWORD)
    public ProfileService.Profile changePassword(@Valid @RequestBody PasswordChangeRequest request,
            Authentication authentication, HttpServletRequest httpRequest) {
        AuthenticatedUser actor = principal(authentication);
        passwords.getObject().change(actor, request.currentPassword(), request.newPassword());
        HttpSession session = httpRequest.getSession(false);
        if (session != null) {
            session.removeAttribute(SessionLifecycleFilter.ATTR_MUST_CHANGE_PASSWORD);
        }
        sessionRegistry.revokeOthers(actor.userId(), session == null ? null : session.getId());
        return profiles.getObject().current(actor);
    }

    private static AuthenticatedUser principal(Authentication authentication) {
        if (!(authentication.getPrincipal() instanceof AuthenticatedUser user)) {
            // 非本服务签发的主体（如外部装配的认证）没有完整的用户信息，按未登录处理
            throw new AuthenticationFailed("AUTH_NO_SESSION");
        }
        return user;
    }

    /**
     * 登出：会话失效并清理上下文。
     *
     * @param request 当前请求
     * @return 确认
     */
    @PostMapping(PATH_LOGOUT)
    public LogoutResponse logout(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            try {
                sessionRegistry.unregister(session.getId());
                session.invalidate();
            } catch (IllegalStateException ignored) {
                // 已被并发请求或过滤器失效：登出保持幂等
            }
        }
        SecurityContextHolder.clearContext();
        return new LogoutResponse(true);
    }

    /**
     * @param userId      平台用户 ID
     * @param displayName 展示名
     * @param username    登录名
     */
    public record MeResponse(String userId, String displayName, String username) {
    }

    /** 本人改密入参（docs/24 §4.3）。 */
    public record PasswordChangeRequest(
            @jakarta.validation.constraints.NotBlank String currentPassword,
            @jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(max = 128) String newPassword) {
    }

    /**
     * @param ok 恒为 true
     */
    public record LogoutResponse(boolean ok) {
    }
}
