package io.specferry.apps.server.api.dto;

import java.time.Instant;

/**
 * 一条有效权限来源（P1-04）：某个动作由哪个角色在哪个作用域授予。
 *
 * @param action    权限码（Action.code()）
 * @param roleCode  授予该动作的角色编码
 * @param roleId    角色 ID
 * @param scopeType 作用域类型（workspace/project）
 * @param scopeId   作用域 ID
 * @param expiresAt 绑定过期时间（UTC），null 表示不过期
 */
public record PermissionGrant(
        String action,
        String roleCode,
        String roleId,
        String scopeType,
        String scopeId,
        Instant expiresAt) {
}
