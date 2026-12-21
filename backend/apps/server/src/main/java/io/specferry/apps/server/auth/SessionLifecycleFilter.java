package io.specferry.apps.server.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.specferry.apps.server.api.ApiError;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * 会话生命周期过滤器：每次请求校验会话的空闲超时（idle）与绝对超时（absolute），并检查会话是否
 * 已被 {@link AuthSessionRegistry} 撤销。超时或被撤销时使会话失效并返回统一 401
 * （{@link ApiError#UNAUTHENTICATED}，{@code application/json;charset=UTF-8}）。
 *
 * <p>会话在登录成功时写入 {@link #ATTR_LOGIN_AT}（绝对超时起点）与 {@link #ATTR_LAST_ACCESS_AT}
 * （最近访问时间）；通过校验后刷新最近访问时间。登录/引导端点即使携带已过期或已撤销的旧会话也
 * 继续放行（只失效旧会话），避免用户无法重新登录。
 */
public class SessionLifecycleFilter extends OncePerRequestFilter {

    /** 会话属性：登录时间（绝对超时起点）。 */
    public static final String ATTR_LOGIN_AT = "specferry.auth.loginAt";

    /** 会话属性：最近访问时间（空闲超时起点）。 */
    public static final String ATTR_LAST_ACCESS_AT = "specferry.auth.lastAccessAt";

    /** 会话属性：首登强制改密标记（docs/24 §4.4），由登录成功时按 {@code must_change_password} 写入。 */
    public static final String ATTR_MUST_CHANGE_PASSWORD = "specferry.auth.mustChangePassword";

    private static final String JSON_UTF8 = "application/json;charset=UTF-8";

    private final AuthSessionRegistry sessionRegistry;

    private final ObjectMapper objectMapper;

    private final Duration idleTimeout;

    private final Duration absoluteTimeout;

    private final Clock clock;

    /**
     * @param sessionRegistry 会话注册表（撤销判定）
     * @param objectMapper    错误响应序列化
     * @param idleTimeout     空闲超时时长（默认 30 分钟）
     * @param absoluteTimeout 绝对超时时长（默认 8 小时）
     */
    public SessionLifecycleFilter(AuthSessionRegistry sessionRegistry, ObjectMapper objectMapper,
            Duration idleTimeout, Duration absoluteTimeout) {
        this(sessionRegistry, objectMapper, idleTimeout, absoluteTimeout, Clock.systemUTC());
    }

    /** 指定时钟，供测试注入。 */
    SessionLifecycleFilter(AuthSessionRegistry sessionRegistry, ObjectMapper objectMapper,
            Duration idleTimeout, Duration absoluteTimeout, Clock clock) {
        this.sessionRegistry = Objects.requireNonNull(sessionRegistry, "sessionRegistry must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.idleTimeout = Objects.requireNonNull(idleTimeout, "idleTimeout must not be null");
        this.absoluteTimeout = Objects.requireNonNull(absoluteTimeout, "absoluteTimeout must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        HttpSession session = request.getSession(false);
        if (session == null) {
            chain.doFilter(request, response);
            return;
        }
        String sessionId = session.getId();
        boolean publicAuthEndpoint = isPublicAuthEndpoint(request);

        if (sessionRegistry.isRevoked(sessionId)) {
            sessionRegistry.acknowledgeRevocation(sessionId);
            sessionRegistry.unregister(sessionId);
            invalidate(session);
            if (publicAuthEndpoint) {
                chain.doFilter(request, response);
                return;
            }
            writeUnauthenticated(response, "会话已失效，请重新登录");
            return;
        }

        Object loginAtAttribute = session.getAttribute(ATTR_LOGIN_AT);
        if (!(loginAtAttribute instanceof Instant loginAt)) {
            // 非本服务登录建立的会话（或尚未登录），不做超时判定
            chain.doFilter(request, response);
            return;
        }
        Instant lastAccessAt = session.getAttribute(ATTR_LAST_ACCESS_AT) instanceof Instant last
                ? last : loginAt;
        Instant now = clock.instant();
        boolean absoluteExpired = now.isAfter(loginAt.plus(absoluteTimeout));
        boolean idleExpired = now.isAfter(lastAccessAt.plus(idleTimeout));
        if (absoluteExpired || idleExpired) {
            sessionRegistry.unregister(sessionId);
            invalidate(session);
            if (publicAuthEndpoint) {
                chain.doFilter(request, response);
                return;
            }
            writeUnauthenticated(response, "会话已过期，请重新登录");
            return;
        }
        session.setAttribute(ATTR_LAST_ACCESS_AT, now);
        // 首登强制改密（docs/24 §4.4）：只放行本人改密、当前用户与登出，其余一律 403。
        if (Boolean.TRUE.equals(session.getAttribute(ATTR_MUST_CHANGE_PASSWORD))
                && !isPasswordChangeAllowed(request)) {
            writeForbidden(response, ApiError.PASSWORD_CHANGE_REQUIRED, "首次登录须先修改密码");
            return;
        }
        chain.doFilter(request, response);
    }

    /** 强制改密期间放行的请求：改密、当前用户、登出。 */
    private static boolean isPasswordChangeAllowed(HttpServletRequest request) {
        return switch (request.getMethod()) {
            case "GET" -> matches(request, AuthController.PATH_ME);
            case "PUT" -> matches(request, AuthController.PATH_PASSWORD);
            case "POST" -> matches(request, AuthController.PATH_LOGOUT);
            default -> false;
        };
    }

    private static boolean matches(HttpServletRequest request, String path) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri != null && uri.startsWith(contextPath)) {
            uri = uri.substring(contextPath.length());
        }
        return path.equals(uri);
    }

    /** 登录/引导端点：允许旧会话失效后继续完成重新登录（第三方登录入口同一待遇，docs/25 §4.3）。 */
    private static boolean isPublicAuthEndpoint(HttpServletRequest request) {
        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path != null && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        return AuthController.PATH_REGISTER.equals(path) || AuthController.PATH_LOGIN.equals(path)
                || AuthController.PATH_BOOTSTRAP.equals(path)
                || (io.specferry.apps.server.api.ExternalAuthController.PATH_PROVIDER_LOGIN.equals(path)
                        && "POST".equals(request.getMethod()));
    }

    private static void invalidate(HttpSession session) {
        try {
            session.invalidate();
        } catch (IllegalStateException ignored) {
            // 并发请求已失效：保持幂等
        }
    }

    private void writeUnauthenticated(HttpServletResponse response, String message) throws IOException {
        writeProblem(response, HttpServletResponse.SC_UNAUTHORIZED, ApiError.UNAUTHENTICATED, message);
    }

    private void writeForbidden(HttpServletResponse response, String code, String message) throws IOException {
        writeProblem(response, HttpServletResponse.SC_FORBIDDEN, code, message);
    }

    private void writeProblem(HttpServletResponse response, int status, String code, String message) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        SecurityContextHolder.clearContext();
        response.setStatus(status);
        response.setContentType(JSON_UTF8);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(response.getWriter(), ApiError.of(code, message));
    }
}
