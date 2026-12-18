package io.specferry.apps.server.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.specferry.apps.server.api.ApiError;
import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 会话生命周期过滤器：空闲超时、绝对超时、撤销与登录端点放行。
 */
class SessionLifecycleFilterTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    /** 可推进的固定时钟。 */
    private static final class MutableClock extends Clock {

        private Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final MutableClock clock = new MutableClock(START);
    private final AuthSessionRegistry registry = new AuthSessionRegistry();
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private final SessionLifecycleFilter filter = new SessionLifecycleFilter(registry, objectMapper,
            Duration.ofMinutes(30), Duration.ofHours(8), clock);

    @Test
    void activeSessionIsRefreshedAndPassesThrough() throws Exception {
        MockHttpSession session = newSession(START, START);
        clock.advance(Duration.ofMinutes(10));
        MockHttpServletRequest request = requestWithSession(session, "/api/v1/projects");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(session.getAttribute(SessionLifecycleFilter.ATTR_LAST_ACCESS_AT))
                .isEqualTo(clock.instant());
    }

    @Test
    void idleExpiredSessionIsInvalidatedAndRejected() throws Exception {
        MockHttpSession session = newSession(START, START);
        clock.advance(Duration.ofMinutes(31));
        MockHttpServletRequest request = requestWithSession(session, "/api/v1/projects");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentType()).isEqualTo("application/json;charset=UTF-8");
        assertThat(response.getContentAsString()).contains(ApiError.UNAUTHENTICATED);
        assertThat(session.isInvalid()).isTrue();
    }

    @Test
    void absoluteExpiredSessionIsRejectedEvenWhenRecentlyAccessed() throws Exception {
        // 8 小时 1 秒前登录，但 1 分钟前刚访问：绝对超时仍应生效
        MockHttpSession session = newSession(START.minus(Duration.ofHours(8)).minusSeconds(1),
                START.minus(Duration.ofMinutes(1)));
        MockHttpServletRequest request = requestWithSession(session, "/api/v1/projects");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains(ApiError.UNAUTHENTICATED);
        assertThat(session.isInvalid()).isTrue();
    }

    @Test
    void revokedSessionIsRejected() throws Exception {
        MockHttpSession session = newSession(START, START);
        ObjectId userId = ObjectId.newId();
        registry.register(userId, session.getId());
        registry.revokeUser(userId);
        MockHttpServletRequest request = requestWithSession(session, "/api/v1/projects");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentType()).isEqualTo("application/json;charset=UTF-8");
        assertThat(response.getContentAsString()).contains(ApiError.UNAUTHENTICATED);
        assertThat(session.isInvalid()).isTrue();
    }

    @Test
    void expiredSessionOnLoginEndpointIsInvalidatedButAllowedThrough() throws Exception {
        MockHttpSession session = newSession(START.minus(Duration.ofHours(9)), START);
        MockHttpServletRequest request = requestWithSession(session, AuthController.PATH_LOGIN);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(session.isInvalid()).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    private static MockHttpSession newSession(Instant loginAt, Instant lastAccessAt) {
        MockHttpSession session = (MockHttpSession) new MockHttpServletRequest().getSession(true);
        session.setAttribute(SessionLifecycleFilter.ATTR_LOGIN_AT, loginAt);
        session.setAttribute(SessionLifecycleFilter.ATTR_LAST_ACCESS_AT, lastAccessAt);
        return session;
    }

    private static MockHttpServletRequest requestWithSession(MockHttpSession session, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setSession(session);
        return request;
    }
}
