package io.specferry.apps.server.api.dto;

import java.util.List;

/**
 * 成员有效权限解释（P1-04）：用于回答「为何可以发布 / 谁改变了权限」。
 *
 * @param projectId   项目 ID
 * @param userId      目标用户 ID
 * @param username    登录名（identity.subject）
 * @param displayName 展示名
 * @param state       账号状态
 * @param actions     去重后的有效权限码列表（升序）
 * @param grants      每条有效权限的来源角色与作用域
 */
public record EffectivePermissionsResponse(
        String projectId,
        String userId,
        String username,
        String displayName,
        String state,
        List<String> actions,
        List<PermissionGrant> grants) {

    public EffectivePermissionsResponse {
        actions = actions == null ? List.of() : List.copyOf(actions);
        grants = grants == null ? List.of() : List.copyOf(grants);
    }
}
