package io.specferry.apps.server.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 会话建立（docs/25 §4.2 第一批）：从 {@code AuthController.login} 抽出，本地登录与第三方登录
 * 复用同一套。登录成功后轮换会话 ID（旧会话失效，防会话固定），把 {@link AuthenticatedUser} 写入新
 * {@code HttpSession}（IF_REQUIRED），记录登录/最近访问时间供 {@code SessionLifecycleFilter} 做空闲
 * 与绝对超时判定，保存安全上下文并登记会话。
 *
 * <p>具体类，由 {@code AuthAutoConfiguration} 手工装配（依赖 {@link AuthSessionRegistry}）。
 */
public class SessionService {

    /** 与安全链默认的 SecurityContextHolderFilter 使用同一会话属性键。 */
    private final SecurityContextRepository securityContextRepository = new HttpSessionSecurityContextRepository();

    private final AuthSessionRegistry sessionRegistry;

    public SessionService(AuthSessionRegistry sessionRegistry) {
        this.sessionRegistry = Objects.requireNonNull(sessionRegistry, "sessionRegistry must not be null");
    }

    /**
     * 建立已登录会话：轮换会话 ID、写会话属性、保存安全上下文并登记会话。
     *
     * @param request            当前请求
     * @param response           当前响应
     * @param userId             平台用户 ID
     * @param username           登录名
     * @param displayName        展示名
     * @param mustChangePassword 首登强制改密标记（docs/24 §4.4）；第三方登录建号恒为 false
     * @return 已认证主体
     */
    public AuthenticatedUser establish(HttpServletRequest request, HttpServletResponse response,
            io.specferry.core.model.ObjectId userId, String username, String displayName,
            boolean mustChangePassword) {
        AuthenticatedUser user = new AuthenticatedUser(userId, username, displayName);
        // 会话固定防护：登录成功轮换会话 ID（旧会话立即失效，旧 ID 不可继续使用）
        HttpSession existingSession = request.getSession(false);
        if (existingSession != null) {
            try {
                sessionRegistry.unregister(existingSession.getId());
                existingSession.invalidate();
            } catch (IllegalStateException ignored) {
                // 已被并发请求或过滤器失效：继续创建新会话
            }
        }
        HttpSession session = request.getSession(true);
        Instant now = Instant.now();
        session.setAttribute(SessionLifecycleFilter.ATTR_LOGIN_AT, now);
        session.setAttribute(SessionLifecycleFilter.ATTR_LAST_ACCESS_AT, now);
        // 首登强制改密（docs/24 §4.4）：会话带标记，过滤器只放行改密相关请求
        if (mustChangePassword) {
            session.setAttribute(SessionLifecycleFilter.ATTR_MUST_CHANGE_PASSWORD, Boolean.TRUE);
        }
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(user, null, List.of()));
        SecurityContextHolder.setContext(context);
        // SessionCreationPolicy.IF_REQUIRED：登录成功时创建/复用轮换后的会话并持久化上下文
        securityContextRepository.saveContext(context, request, response);
        sessionRegistry.register(user.userId(), session.getId());
        return user;
    }
}
