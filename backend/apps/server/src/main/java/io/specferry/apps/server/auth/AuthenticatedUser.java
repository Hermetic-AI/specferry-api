package io.specferry.apps.server.auth;

import io.specferry.core.model.ObjectId;

import java.security.Principal;
import java.util.Objects;

/**
 * 会话中的已认证主体。{@link #getName()} 返回登录名（{@code identity.subject}），与
 * {@code ChangeService.submit} 按主体名解析真实用户的约定一致（docs/04 §2–§3）。
 *
 * @param userId      平台用户 ID
 * @param username    登录名
 * @param displayName 展示名
 */
public record AuthenticatedUser(ObjectId userId, String username, String displayName) implements Principal {

    public AuthenticatedUser {
        Objects.requireNonNull(userId, "userId must not be null");
        Objects.requireNonNull(username, "username must not be null");
        Objects.requireNonNull(displayName, "displayName must not be null");
    }

    @Override
    public String getName() {
        return username;
    }
}
