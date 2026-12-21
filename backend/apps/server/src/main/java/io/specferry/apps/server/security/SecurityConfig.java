package io.specferry.apps.server.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.specferry.apps.server.api.ApiError;
import io.specferry.apps.server.api.DocShareController;
import io.specferry.apps.server.api.ExternalAuthController;
import io.specferry.apps.server.auth.AuthController;
import io.specferry.apps.server.auth.AuthSessionRegistry;
import io.specferry.apps.server.auth.SessionLifecycleFilter;
import io.specferry.apps.server.web.MetaController;
import io.specferry.apps.server.web.TraceIdFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * 安全链（docs/04 §2–§3）。
 *
 * <p>仅探针、元信息、API 说明、登录/引导与凭令牌只读的文档分享允许匿名访问；登录由
 * {@code AuthController} 程序化写入 {@code HttpSession}（{@code SessionCreationPolicy.IF_REQUIRED}），
 * 会话 Cookie 为 HttpOnly + SameSite（见 {@code application.yml}）。资源级鉴权由
 * {@code JdbcProjectAccessGuard} 在服务层执行，拒绝经 {@code AccessDeniedHandler} 统一为 403。
 *
 * <p>CSRF 令牌放在脚本可读的 Cookie 中（同站 BFF 形态），供工作台读取后回传请求头；
 * 登录与引导码兑换是认证前端点，免 CSRF。
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
public class SecurityConfig {

    static final String HEALTH = "/actuator/health/**";
    static final String SWAGGER_DOCS = "/docs";
    static final String SWAGGER_UI = "/swagger-ui/**";
    static final String SWAGGER_UI_HTML = "/swagger-ui.html";
    static final String API_DOCS = "/v3/api-docs/**";

    /** 第三方登录入口（docs/25 §4.3）：POST 登录免 CSRF，start/callback 是 GET，均匿名可访问。 */
    static final org.springframework.security.web.util.matcher.RequestMatcher EXTERNAL_LOGIN =
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST,
                    ExternalAuthController.PATH_PROVIDER_LOGIN);

    /** 统一 JSON 错误响应类型：显式声明 UTF-8，避免客户端按默认编码误解中文消息。 */
    private static final String JSON_UTF8 = "application/json;charset=UTF-8";

    /** 会话注册表（单实例内存实现；多实例需改为共享会话存储）。 */
    @Bean
    AuthSessionRegistry authSessionRegistry() {
        return new AuthSessionRegistry();
    }

    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http, TraceIdFilter traceIdFilter, ObjectMapper objectMapper,
            AuthSessionRegistry sessionRegistry,
            @Value("${specferry.session.idle-timeout-minutes:30}") long idleTimeoutMinutes,
            @Value("${specferry.session.absolute-timeout-hours:8}") long absoluteTimeoutHours)
            throws Exception {
        CsrfTokenRepository csrfTokenRepository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        var publicShare = PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, DocShareController.PUBLIC_SHARE);
        SessionLifecycleFilter sessionLifecycleFilter = new SessionLifecycleFilter(sessionRegistry, objectMapper,
                Duration.ofMinutes(idleTimeoutMinutes), Duration.ofHours(absoluteTimeoutHours)) {
            @Override
            protected boolean shouldNotFilter(HttpServletRequest request) {
                // 公开快照只凭链接读取，不续期，也不因浏览器携带了过期的工作台会话而拒绝。
                return publicShare.matches(request);
            }
        };
        http
                .csrf(csrf -> csrf
                        .csrfTokenRepository(csrfTokenRepository)
                        .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler())
                        .ignoringRequestMatchers(HEALTH, AuthController.PATH_REGISTER, AuthController.PATH_LOGIN,
                                AuthController.PATH_BOOTSTRAP)
                        .ignoringRequestMatchers(EXTERNAL_LOGIN))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(publicShare).permitAll()
                        .requestMatchers(HEALTH, MetaController.PATH,
                                AuthController.PATH_REGISTER, AuthController.PATH_LOGIN, AuthController.PATH_BOOTSTRAP,
                                ExternalAuthController.PATH_PROVIDER_LOGIN, ExternalAuthController.PATH_PROVIDER_START,
                                ExternalAuthController.PATH_PROVIDER_CALLBACK,
                                SWAGGER_DOCS, SWAGGER_UI, SWAGGER_UI_HTML, API_DOCS).permitAll()
                        .anyRequest().authenticated())
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, authException) ->
                                writeProblem(objectMapper, response, HttpStatus.UNAUTHORIZED,
                                        ApiError.UNAUTHENTICATED, "需要登录后访问"))
                        .accessDeniedHandler((request, response, accessDeniedException) ->
                                writeProblem(objectMapper, response, HttpStatus.FORBIDDEN,
                                        ApiError.FORBIDDEN, "没有执行该操作的权限")))
                .addFilterBefore(traceIdFilter, CsrfFilter.class)
                // 排在追踪过滤器之后、CSRF 之前：超时/撤销时返回带 traceId 的统一 401
                .addFilterBefore(sessionLifecycleFilter, CsrfFilter.class)
                .addFilterAfter(new CsrfCookieFilter(), CsrfFilter.class);
        return http.build();
    }

    /** 首次响应即下发 CSRF Cookie，工作台脚本才读得到令牌。 */
    static final class CsrfCookieFilter extends OncePerRequestFilter {

        @Override
        protected void doFilterInternal(
                HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            CsrfToken csrfToken = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
            if (csrfToken != null) {
                // 读取令牌会触发延迟加载，从而把令牌写入 Cookie
                csrfToken.getToken();
            }
            chain.doFilter(request, response);
        }
    }

    private static void writeProblem(
            ObjectMapper objectMapper, HttpServletResponse response, HttpStatus status, String code, String message)
            throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(status.value());
        response.setContentType(JSON_UTF8);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(response.getWriter(), ApiError.of(code, message));
    }
}
