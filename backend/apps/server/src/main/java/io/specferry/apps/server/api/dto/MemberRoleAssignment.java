package io.specferry.apps.server.api.dto;

import java.time.Instant;

/**
 * 成员的一条角色绑定（P1-04）：角色码 + 作用域（workspace/project）+ 作用域 ID + 过期时间。
 *
 * @param roleCode  角色编码
 * @param scope     作用域类型：workspace 或 project
 * @param scopeId   作用域 ID（空间 ID 或项目 ID）
 * @param expiresAt 过期时间（UTC），null 表示不过期
 */
public record MemberRoleAssignment(String roleCode, String scope, String scopeId, Instant expiresAt) {
}
