package io.specferry.apps.server.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 为每个请求分配追踪 ID，写入 MDC（日志键 {@code traceId}）、错误响应与响应头 {@code X-Trace-Id}。
 *
 * <p>调用方传入的 ID 只有在是合法的十六进制 UUID 时才被沿用，否则重新生成，防止日志注入。
 */
public class TraceIdFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Trace-Id";

    public static final String MDC_KEY = "traceId";

    private static final Pattern HEX_32 = Pattern.compile("^[0-9a-f]{32}$");

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String traceId = normalize(request.getHeader(HEADER));
        MDC.put(MDC_KEY, traceId);
        response.setHeader(HEADER, traceId);
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_KEY);
        }
    }

    /** 接受带或不带连字符的 UUID，统一为 32 位小写十六进制。 */
    static String normalize(String incoming) {
        if (incoming != null) {
            String candidate = incoming.trim().toLowerCase(Locale.ROOT).replace("-", "");
            if (HEX_32.matcher(candidate).matches()) {
                return candidate;
            }
        }
        return UUID.randomUUID().toString().replace("-", "");
    }
}
