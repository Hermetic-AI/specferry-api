package io.specferry.apps.server.auth;

import io.specferry.core.model.ObjectId;

import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话注册表：记录 {@code userId -> sessionIds}，支持按用户撤销全部会话（成员角色调整/停用等
 * 场景由调用方触发），被撤销的会话在后续请求中由 {@link SessionLifecycleFilter} 失效并返回 401。
 *
 * <p>P0 为单实例内存实现：扩到多实例前需切换为共享会话存储（如 Spring Session + Redis），
 * 并让撤销状态在多实例间共享（docs/04 §3「扩到多实例前切共享 BlobStore、共享会话」）。
 */
public class AuthSessionRegistry {

    /** 撤销记录上限：超过后清理超过保留时长的旧记录，避免无界增长。 */
    static final int MAX_REVOKED_ENTRIES = 10000;

    /** 撤销记录保留时长：默认会话绝对超时为 8 小时，超过后旧会话本身已不可用。 */
    private static final Duration REVOKED_RETENTION = Duration.ofHours(8);

    /** 用户到其活跃会话 ID 的映射。 */
    private final ConcurrentHashMap<ObjectId, Set<String>> sessionsByUser = new ConcurrentHashMap<>();

    /** 会话 ID 到所属用户的映射，便于登出/过期时反查并清理。 */
    private final ConcurrentHashMap<String, ObjectId> userBySession = new ConcurrentHashMap<>();

    /** 已撤销会话 ID 到撤销时间的映射；被过滤器拒绝后清除。 */
    private final ConcurrentHashMap<String, Instant> revokedAt = new ConcurrentHashMap<>();

    /**
     * 注册登录成功后的会话。
     *
     * @param userId    平台用户 ID
     * @param sessionId 新会话 ID
     */
    public void register(ObjectId userId, String sessionId) {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(sessionId, "sessionId must not be null");
        ObjectId previous = userBySession.put(sessionId, userId);
        if (previous != null && !previous.equals(userId)) {
            removeFromUser(previous, sessionId);
        }
        sessionsByUser.computeIfAbsent(userId, key -> ConcurrentHashMap.newKeySet()).add(sessionId);
        revokedAt.remove(sessionId);
    }

    /**
     * 解除会话映射（登出、过期或会话轮换时调用），不影响撤销状态。
     *
     * @param sessionId 会话 ID
     */
    public void unregister(String sessionId) {
        if (sessionId == null) {
            return;
        }
        ObjectId userId = userBySession.remove(sessionId);
        if (userId != null) {
            removeFromUser(userId, sessionId);
        }
    }

    /**
     * 撤销指定用户的全部会话：标记其所有会话 ID 为已撤销，后续携带这些会话的请求返回 401。
     *
     * @param userId 平台用户 ID
     * @return 被撤销的会话数量
     */
    public int revokeUser(ObjectId userId) {
        Objects.requireNonNull(userId, "userId must not be null");
        Set<String> sessionIds = sessionsByUser.remove(userId);
        if (sessionIds == null || sessionIds.isEmpty()) {
            return 0;
        }
        Instant now = Instant.now();
        int revoked = 0;
        for (String sessionId : sessionIds) {
            userBySession.remove(sessionId);
            revokedAt.put(sessionId, now);
            revoked++;
        }
        purgeRevokedIfNeeded(now);
        return revoked;
    }

    /**
     * 撤销指定用户除保留会话外的全部会话（docs/24 §4.4：本人改密后撤销「其他」会话，当前会话保留）。
     *
     * @param userId 平台用户 ID
     * @param keepSessionId 保留（不撤销）的会话 ID，通常为当前会话
     * @return 被撤销的会话数量
     */
    public int revokeOthers(ObjectId userId, String keepSessionId) {
        Objects.requireNonNull(userId, "userId must not be null");
        Set<String> sessionIds = sessionsByUser.get(userId);
        if (sessionIds == null || sessionIds.isEmpty()) {
            return 0;
        }
        Instant now = Instant.now();
        int revoked = 0;
        for (String sessionId : sessionIds) {
            if (sessionId.equals(keepSessionId)) {
                continue;
            }
            userBySession.remove(sessionId);
            revokedAt.put(sessionId, now);
            sessionsByUser.get(userId).remove(sessionId);
            revoked++;
        }
        purgeRevokedIfNeeded(now);
        return revoked;
    }

    /**
     * 会话是否已被撤销。
     *
     * @param sessionId 会话 ID
     */
    public boolean isRevoked(String sessionId) {
        return sessionId != null && revokedAt.containsKey(sessionId);
    }

    /**
     * 确认撤销已被处理（会话已失效），清理撤销记录。
     *
     * @param sessionId 会话 ID
     */
    public void acknowledgeRevocation(String sessionId) {
        if (sessionId != null) {
            revokedAt.remove(sessionId);
        }
    }

    private void removeFromUser(ObjectId userId, String sessionId) {
        Set<String> sessionIds = sessionsByUser.get(userId);
        if (sessionIds == null) {
            return;
        }
        sessionIds.remove(sessionId);
        if (sessionIds.isEmpty()) {
            sessionsByUser.remove(userId, sessionIds);
        }
    }

    private void purgeRevokedIfNeeded(Instant now) {
        if (revokedAt.size() < MAX_REVOKED_ENTRIES) {
            return;
        }
        Instant threshold = now.minus(REVOKED_RETENTION);
        revokedAt.entrySet().removeIf(entry -> entry.getValue().isBefore(threshold));
        if (revokedAt.size() >= MAX_REVOKED_ENTRIES) {
            // 仍超限：淘汰最旧的一批撤销记录，保证容量有界（撤销会话通常很快被拒绝并失效）
            int excess = revokedAt.size() - MAX_REVOKED_ENTRIES + 1;
            Iterator<Map.Entry<String, Instant>> iterator = revokedAt.entrySet().iterator();
            while (iterator.hasNext() && excess-- > 0) {
                iterator.next();
                iterator.remove();
            }
        }
    }
}
