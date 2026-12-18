package io.specferry.apps.server.api.dto;

import java.util.List;

/**
 * 项目成员视图（P1-04）：账号信息 + 生效的角色绑定 + 汇总后的有效权限码集合。
 *
 * @param userId      用户 ID
 * @param username    登录名（identity.subject）
 * @param displayName 展示名
 * @param state       账号状态（ACTIVE/DISABLED）
 * @param roles       生效的角色绑定列表（workspace/project 作用域，未过期）
 * @param permissions 有效权限码集合（经 role_action 汇总，未过期且为空间有效成员）
 */
public record ProjectMemberView(
        String userId,
        String username,
        String displayName,
        String state,
        List<MemberRoleAssignment> roles,
        List<String> permissions) {

    public ProjectMemberView {
        roles = roles == null ? List.of() : List.copyOf(roles);
        permissions = permissions == null ? List.of() : List.copyOf(permissions);
    }
}
