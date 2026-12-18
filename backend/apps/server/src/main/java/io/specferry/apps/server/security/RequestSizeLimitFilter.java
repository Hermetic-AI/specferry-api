package io.specferry.apps.server.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.specferry.apps.server.api.ApiError;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 请求体大小硬闸（P1-07）：对带请求体的写方法按 {@code Content-Length} 提前拒绝超大请求，
 * 避免把数百 MB 的 JSON 读入内存后再由服务层限额拒绝。
 *
 * <p>阈值取导入上限的 2 倍（{@code specferry.limits.max-import-bytes * 2}），为合法但接近上限的
 * 请求留出包装/转义余量；精确的业务限额仍由服务层按各自规则校验。没有 {@code Content-Length}
 * 的分块请求不在此拦截，交由服务层限额兜底。
 *
 * <p>作为 Servlet 过滤器 Bean 由 Spring Boot 自动注册，默认顺序在 Spring Security 过滤链之后：
 * 认证、CSRF 与 traceId 均已处理，超限时直接返回 413 + 统一 {@link ApiError} 响应体。
 */
@Component
public class RequestSizeLimitFilter extends OncePerRequestFilter {

    /** 超限错误码（与 {@link ApiError} 中其他稳定错误码并列，客户端据此分支）。 */
    public static final String CODE_PAYLOAD_TOO_LARGE = "PAYLOAD_TOO_LARGE";

    /** 阈值倍数：Content-Length 超过导入上限的 2 倍即拒绝。 */
    private static final long BODY_LIMIT_MULTIPLIER = 2L;

    private static final long DEFAULT_MAX_IMPORT_BYTES = 10L * 1024 * 1024;

    private static final String JSON_UTF8 = "application/json;charset=UTF-8";

    private final ObjectMapper objectMapper;
    private final long maxBodyBytes;

    public RequestSizeLimitFilter(ObjectMapper objectMapper,
            @Value("${specferry.limits.max-import-bytes:10485760}") long maxImportBytes) {
        // 独立构造的测试上下文未必注入 Spring Boot 的 JavaTime 模块，显式注册避免 ApiError.timestamp 序列化失败
        this.objectMapper = objectMapper.copy().findAndRegisterModules();
        long base = maxImportBytes <= 0 ? DEFAULT_MAX_IMPORT_BYTES : maxImportBytes;
        this.maxBodyBytes = base > Long.MAX_VALUE / BODY_LIMIT_MULTIPLIER
                ? Long.MAX_VALUE
                : base * BODY_LIMIT_MULTIPLIER;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String method = request.getMethod();
        return !("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long contentLength = request.getContentLengthLong();
        if (contentLength > maxBodyBytes) {
            writePayloadTooLarge(response);
            return;
        }
        chain.doFilter(request, response);
    }

    private void writePayloadTooLarge(HttpServletResponse response) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(HttpStatus.PAYLOAD_TOO_LARGE.value());
        response.setContentType(JSON_UTF8);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(response.getWriter(),
                ApiError.of(CODE_PAYLOAD_TOO_LARGE, "请求体超过大小上限"));
    }
}
