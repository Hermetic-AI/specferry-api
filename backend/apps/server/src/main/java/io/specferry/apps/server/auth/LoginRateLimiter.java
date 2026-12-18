package io.specferry.apps.server.auth;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 登录失败限速器（docs/04 §3：限速）。内存滑动窗口，双维度限速：
 * <ul>
 *   <li>「IP + 用户名」维度：同一 IP 针对同一用户名在 {@link #WINDOW} 内累计 {@link #MAX_FAILURES}
 *       次失败即锁定 {@link #WINDOW}；</li>
 *   <li>IP 全局维度：同一 IP 在 {@link #WINDOW} 内累计 {@link #MAX_IP_FAILURES} 次失败（不区分
 *       用户名）即锁定该 IP {@link #WINDOW}，用于抵御撞库/枚举。</li>
 * </ul>
 *
 * <p>锁定期间不随新的失败延长截止时间。登录成功只清除该「IP + 用户名」维度的失败记录，不清除
 * IP 全局计数（避免用有效账号刷掉攻击计数）。状态容量有界：最多保留 {@link #MAX_ENTRIES} 条，
 * 写入时按周期或超限触发过期条目清理，仍超限则优先淘汰最久未更新的非锁定条目。
 *
 * <p>状态仅存于当前进程：P0 为单机部署（docs/04 §4.1），扩多实例前需换成共享会话与共享限速
 * （docs/04 §3「单机先用磁盘，扩到多实例前切共享 BlobStore、共享会话」）。
 */
@Component
public class LoginRateLimiter {

    /** 滑动窗口长度与锁定时长：15 分钟内 5 次失败锁 15 分钟。 */
    static final Duration WINDOW = Duration.ofMinutes(15);
    static final int MAX_FAILURES = 5;

    /** 同一 IP 全局失败阈值：15 分钟内 50 次失败锁定该 IP 15 分钟。 */
    static final int MAX_IP_FAILURES = 50;

    /** 状态条目上限：避免大量随机用户名/IP 造成内存无界增长。 */
    static final int MAX_ENTRIES = 10000;

    /** 每写入多少次触发一次过期条目清理，避免每次写入全表扫描。 */
    private static final int CLEANUP_INTERVAL = 256;

    /** 未知 IP 维度：兼容旧 1 参方法（如服务层直调或既有测试）。 */
    static final String UNKNOWN_IP = "";

    private final Clock clock;

    private final ConcurrentHashMap<String, State> states = new ConcurrentHashMap<>();

    /** 距上次清理的写入计数（所有公开写方法均在 synchronized 下访问）。 */
    private int writesSinceCleanup;

    /** 构造限速器，使用系统时钟。 */
    public LoginRateLimiter() {
        this(Clock.systemUTC());
    }

    /** 指定时钟，供测试注入。 */
    LoginRateLimiter(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * 该用户名（未知 IP 维度）是否处于锁定状态；锁定期间即使凭据正确也拒绝。
     *
     * @throws TooManyAttemptsException 锁定中抛出
     */
    public synchronized void checkNotLocked(String username) {
        checkNotLocked(username, UNKNOWN_IP);
    }

    /**
     * 该「IP + 用户名」或该 IP 全局是否处于锁定状态；锁定期间即使凭据正确也拒绝。
     *
     * @param username 登录名
     * @param clientIp 客户端 IP；为空时归入未知 IP 维度
     * @throws TooManyAttemptsException 锁定中抛出
     */
    public synchronized void checkNotLocked(String username, String clientIp) {
        Instant now = Instant.now(clock);
        checkKeyLocked(userKey(username, clientIp), now);
        checkKeyLocked(ipKey(clientIp), now);
    }

    /** 记录一次登录失败（未知 IP 维度）。 */
    public synchronized void recordFailure(String username) {
        recordFailure(username, UNKNOWN_IP);
    }

    /** 记录一次登录失败；「IP + 用户名」与 IP 全局两个维度各自计数，达到阈值即锁定且锁定期间不延长。 */
    public synchronized void recordFailure(String username, String clientIp) {
        Instant now = Instant.now(clock);
        recordFailureForKey(userKey(username, clientIp), MAX_FAILURES, now);
        recordFailureForKey(ipKey(clientIp), MAX_IP_FAILURES, now);
    }

    /** 登录成功：清除该用户名（未知 IP 维度）的失败记录。 */
    public synchronized void recordSuccess(String username) {
        recordSuccess(username, UNKNOWN_IP);
    }

    /** 登录成功：清除该「IP + 用户名」维度的失败记录；IP 全局计数保留。 */
    public synchronized void recordSuccess(String username, String clientIp) {
        states.remove(userKey(username, clientIp));
    }

    /** 当前状态条目数（仅供测试观察容量有界性）。 */
    int stateCount() {
        return states.size();
    }

    private void checkKeyLocked(String key, Instant now) {
        State state = states.get(key);
        if (state != null && state.lockedUntil() != null && now.isBefore(state.lockedUntil())) {
            throw new TooManyAttemptsException("登录尝试过于频繁，请稍后再试");
        }
    }

    private void recordFailureForKey(String key, int maxFailures, Instant now) {
        ensureCapacity(now);
        states.compute(key, (k, state) -> {
            Deque<Instant> failures = state == null ? new ArrayDeque<>() : state.failures();
            evictExpired(failures, now);
            failures.addLast(now);
            boolean alreadyLocked = state != null && state.lockedUntil() != null && now.isBefore(state.lockedUntil());
            // 锁定期间保持原截止时间，不随新失败延长；窗口内的既有失败在解锁后仍参与计数
            Instant lockedUntil = alreadyLocked
                    ? state.lockedUntil()
                    : (failures.size() >= maxFailures ? now.plus(WINDOW) : null);
            return new State(failures, lockedUntil, now);
        });
    }

    /** 写入时惰性/定期清理过期条目，并在容量达到上限时淘汰最旧的非锁定条目。 */
    private void ensureCapacity(Instant now) {
        writesSinceCleanup++;
        if (writesSinceCleanup < CLEANUP_INTERVAL && states.size() < MAX_ENTRIES) {
            return;
        }
        writesSinceCleanup = 0;
        cleanupExpired(now);
        if (states.size() >= MAX_ENTRIES) {
            // 一次淘汰约 10% 的最旧非锁定条目，避免每次写入都全表扫描
            int toEvict = states.size() - MAX_ENTRIES + Math.max(1, MAX_ENTRIES / 10);
            evictOldest(now, toEvict);
        }
    }

    /** 回收未锁定（或锁定已过期）且窗口内无失败记录的条目。 */
    private void cleanupExpired(Instant now) {
        Instant windowStart = now.minus(WINDOW);
        states.entrySet().removeIf(entry -> {
            State state = entry.getValue();
            if (state.lockedUntil() != null && now.isBefore(state.lockedUntil())) {
                return false;
            }
            for (Instant failure : state.failures()) {
                if (!windowStart.isAfter(failure)) {
                    return false;
                }
            }
            return true;
        });
    }

    /** 淘汰最久未更新的条目：优先非锁定条目，全部锁定时才淘汰锁定条目，保证容量有界。 */
    private void evictOldest(Instant now, int toEvict) {
        List<Map.Entry<String, State>> candidates = new ArrayList<>(states.entrySet());
        candidates.sort(Comparator
                .comparing((Map.Entry<String, State> entry) -> isLocked(entry.getValue(), now))
                .thenComparing(entry -> entry.getValue().lastTouched()));
        int removed = 0;
        for (Map.Entry<String, State> entry : candidates) {
            if (removed >= toEvict) {
                break;
            }
            if (states.remove(entry.getKey(), entry.getValue())) {
                removed++;
            }
        }
    }

    private static boolean isLocked(State state, Instant now) {
        return state.lockedUntil() != null && now.isBefore(state.lockedUntil());
    }

    private static void evictExpired(Deque<Instant> failures, Instant now) {
        Instant windowStart = now.minus(WINDOW);
        Iterator<Instant> iterator = failures.iterator();
        while (iterator.hasNext() && windowStart.isAfter(iterator.next())) {
            iterator.remove();
        }
    }

    private static String userKey(String username, String clientIp) {
        String normalizedIp = normalizeIp(clientIp);
        String normalizedUser = username == null ? "" : username;
        return "u:" + normalizedIp.length() + ":" + normalizedIp + ":" + normalizedUser;
    }

    private static String ipKey(String clientIp) {
        return "i:" + normalizeIp(clientIp);
    }

    private static String normalizeIp(String clientIp) {
        return clientIp == null || clientIp.isBlank() ? UNKNOWN_IP : clientIp;
    }

    /** 单个维度的失败窗口、锁定截止时间与最近更新时间。 */
    private record State(Deque<Instant> failures, Instant lockedUntil, Instant lastTouched) {
    }
}
