package io.specferry.apps.server.auth;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 登录失败限速器单元测试：15 分钟窗口内 5 次失败锁定 15 分钟，成功清零，窗口过期自动解锁。
 */
class LoginRateLimiterTest {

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
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    private final LoginRateLimiter limiter = new LoginRateLimiter(clock);

    @Test
    void failuresBelowThresholdDoNotLock() {
        for (int i = 0; i < LoginRateLimiter.MAX_FAILURES - 1; i++) {
            limiter.recordFailure("alice");
        }
        assertThatCode(() -> limiter.checkNotLocked("alice")).doesNotThrowAnyException();
    }

    @Test
    void fifthFailureWithinWindowLocks() {
        for (int i = 0; i < LoginRateLimiter.MAX_FAILURES; i++) {
            limiter.recordFailure("alice");
        }
        assertThatThrownBy(() -> limiter.checkNotLocked("alice"))
                .isInstanceOf(TooManyAttemptsException.class);
    }

    @Test
    void lockExpiresAfterWindow() {
        for (int i = 0; i < LoginRateLimiter.MAX_FAILURES; i++) {
            limiter.recordFailure("alice");
        }
        clock.advance(LoginRateLimiter.WINDOW.plus(Duration.ofSeconds(1)));
        assertThatCode(() -> limiter.checkNotLocked("alice")).doesNotThrowAnyException();
    }

    @Test
    void oldFailuresOutsideWindowDoNotCount() {
        for (int i = 0; i < LoginRateLimiter.MAX_FAILURES - 1; i++) {
            limiter.recordFailure("alice");
        }
        clock.advance(LoginRateLimiter.WINDOW.plus(Duration.ofSeconds(1)));
        // 旧失败已滑出窗口，新的一次失败不足以锁定
        limiter.recordFailure("alice");
        assertThatCode(() -> limiter.checkNotLocked("alice")).doesNotThrowAnyException();
    }

    @Test
    void successClearsFailures() {
        for (int i = 0; i < LoginRateLimiter.MAX_FAILURES; i++) {
            limiter.recordFailure("alice");
        }
        clock.advance(LoginRateLimiter.WINDOW.plus(Duration.ofSeconds(1)));
        limiter.recordSuccess("alice");
        limiter.recordFailure("alice");
        assertThatCode(() -> limiter.checkNotLocked("alice")).doesNotThrowAnyException();
    }

    @Test
    void lockIsNotExtendedByFurtherFailures() {
        for (int i = 0; i < LoginRateLimiter.MAX_FAILURES; i++) {
            limiter.recordFailure("alice");
        }
        Instant lockStart = clock.instant();
        clock.advance(Duration.ofMinutes(14));
        for (int i = 0; i < 3; i++) {
            limiter.recordFailure("alice");
        }
        clock.advance(Duration.ofMinutes(1));
        // 锁定不随失败延长：距首次锁定 15 分钟后解锁
        assertThatCode(() -> limiter.checkNotLocked("alice")).doesNotThrowAnyException();
        assertThat(clock.instant()).isEqualTo(lockStart.plus(LoginRateLimiter.WINDOW));
    }

    @Test
    void usernamesAreIsolated() {
        for (int i = 0; i < LoginRateLimiter.MAX_FAILURES; i++) {
            limiter.recordFailure("alice");
        }
        assertThatCode(() -> limiter.checkNotLocked("bob")).doesNotThrowAnyException();
    }

    @Test
    void ipAndUsernameDimensionIsIsolated() {
        for (int i = 0; i < LoginRateLimiter.MAX_FAILURES; i++) {
            limiter.recordFailure("alice", "203.0.113.1");
        }
        assertThatThrownBy(() -> limiter.checkNotLocked("alice", "203.0.113.1"))
                .isInstanceOf(TooManyAttemptsException.class);
        // 同一用户名换 IP 不受影响；同一 IP 换用户名也不受「IP + 用户名」维度影响
        assertThatCode(() -> limiter.checkNotLocked("alice", "203.0.113.2")).doesNotThrowAnyException();
        assertThatCode(() -> limiter.checkNotLocked("bob", "203.0.113.1")).doesNotThrowAnyException();
    }

    @Test
    void ipGlobalDimensionLocksAfterThreshold() {
        for (int i = 0; i < LoginRateLimiter.MAX_IP_FAILURES; i++) {
            limiter.recordFailure("user-" + i, "203.0.113.9");
        }
        assertThatThrownBy(() -> limiter.checkNotLocked("another-user", "203.0.113.9"))
                .isInstanceOf(TooManyAttemptsException.class);
        assertThatCode(() -> limiter.checkNotLocked("another-user", "203.0.113.10"))
                .doesNotThrowAnyException();
    }

    @Test
    void successDoesNotClearIpGlobalCounter() {
        for (int i = 0; i < LoginRateLimiter.MAX_IP_FAILURES; i++) {
            limiter.recordFailure("user-" + i, "203.0.113.9");
        }
        // 成功登录只清除「IP + 用户名」维度，不清除 IP 全局失败计数
        limiter.recordSuccess("fresh-user", "203.0.113.9");
        assertThatThrownBy(() -> limiter.checkNotLocked("fresh-user", "203.0.113.9"))
                .isInstanceOf(TooManyAttemptsException.class);
    }

    @Test
    void stateCapacityIsBounded() {
        for (int i = 0; i < LoginRateLimiter.MAX_ENTRIES * 2; i++) {
            limiter.recordFailure("user-" + i, "ip-" + i);
        }
        assertThat(limiter.stateCount()).isLessThanOrEqualTo(LoginRateLimiter.MAX_ENTRIES);
    }

    @Test
    void expiredEntriesAreReclaimedOnWrites() {
        for (int i = 0; i < 500; i++) {
            limiter.recordFailure("user-" + i, "ip-" + i);
        }
        clock.advance(LoginRateLimiter.WINDOW.plus(Duration.ofMinutes(1)));
        // 继续写入触发周期清理：窗口外且未锁定的旧条目应被回收
        for (int i = 0; i < 300; i++) {
            limiter.recordFailure("fresh-" + i, "fresh-ip-" + i);
        }
        assertThat(limiter.stateCount()).isLessThan(1000);
    }
}
