package io.specferry.apps.server.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RequestSizeLimitFilter} 单元测试（P1-07）：超阈值写请求直接 413 + 统一错误体，
 * 阈值内请求与无请求体的读方法不受影响。
 */
class RequestSizeLimitFilterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** maxImportBytes=2 → 请求体阈值 4 字节。 */
    private final RequestSizeLimitFilter filter = new RequestSizeLimitFilter(MAPPER, 2L);

    @Test
    void postExceedingTwiceImportLimitIsRejectedWith413() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/projects/p/changes");
        request.setContent("12345".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chainInvoked = new AtomicBoolean(false);

        filter.doFilter(request, response, (req, res) -> chainInvoked.set(true));

        assertThat(chainInvoked).isFalse();
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentType()).startsWith("application/json");
        JsonNode body = MAPPER.readTree(response.getContentAsString());
        assertThat(body.get("code").asText()).isEqualTo(RequestSizeLimitFilter.CODE_PAYLOAD_TOO_LARGE);
        assertThat(body.get("message").asText()).contains("请求体");
    }

    @Test
    void postAtThresholdPassesThrough() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/projects/p/changes");
        request.setContent("1234".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chainInvoked = new AtomicBoolean(false);

        filter.doFilter(request, response, (req, res) -> chainInvoked.set(true));

        assertThat(chainInvoked).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void putAndPatchAreAlsoGuarded() throws Exception {
        for (String method : new String[] {"PUT", "PATCH"}) {
            MockHttpServletRequest request = new MockHttpServletRequest(method, "/api/v1/x");
            request.setContent("12345".getBytes(StandardCharsets.UTF_8));
            MockHttpServletResponse response = new MockHttpServletResponse();

            filter.doFilter(request, response, (req, res) -> {
                throw new AssertionError("超限请求不应进入后续链");
            });

            assertThat(response.getStatus()).isEqualTo(413);
        }
    }

    @Test
    void getWithLargeBodyIsNotGuarded() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/meta");
        request.setContent("1234567890".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chainInvoked = new AtomicBoolean(false);

        filter.doFilter(request, response, (req, res) -> chainInvoked.set(true));

        assertThat(chainInvoked).isTrue();
    }

    @Test
    void chunkedRequestWithoutContentLengthIsLeftToServiceLimits() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/x");
        // 未设置内容：contentLength 为 -1，按分块请求放行，由服务层精确限额兜底
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chainInvoked = new AtomicBoolean(false);

        filter.doFilter(request, response, (req, res) -> chainInvoked.set(true));

        assertThat(chainInvoked).isTrue();
    }

    @Test
    void nonPositiveLimitFallsBackToDefault() throws Exception {
        RequestSizeLimitFilter fallback = new RequestSizeLimitFilter(MAPPER, 0L);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/x");
        request.setContent("12345".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chainInvoked = new AtomicBoolean(false);

        fallback.doFilter(request, response, (req, res) -> chainInvoked.set(true));

        assertThat(chainInvoked).isTrue();
    }
}
