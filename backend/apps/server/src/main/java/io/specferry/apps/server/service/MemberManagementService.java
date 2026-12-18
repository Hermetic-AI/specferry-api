package io.specferry.apps.server.service;

import io.specferry.apps.server.api.dto.EffectivePermissionsResponse;
import io.specferry.apps.server.api.dto.MemberGrantRequestDto;
import io.specferry.apps.server.api.dto.MemberRemovalResponse;
import io.specferry.apps.server.api.dto.MemberUpdateRequestDto;
import io.specferry.apps.server.api.dto.ProjectMemberView;

import java.util.List;

/**
 * 项目成员与角色绑定管理（P1-04）：成员列表、授权/调整/移除、有效权限解释。
 *
 * <p>成员管理动作要求 {@code member.manage}；有效权限解释允许本人或具备 {@code member.manage} 的主体查询。
 * 绑定变更与审计在事务边界内先变更后审计；移除/降级时撤销目标用户会话，保证已有会话行为一致。
 */
public interface MemberManagementService {

    record GrantableRole(String code, List<String> actions) {}

    List<GrantableRole> listRoles(String projectId, String principalName);

    /**
     * 项目成员列表（当前空间成员及其 workspace/project 作用域角色绑定与有效权限）。
     *
     * @param projectId     项目 ID
     * @param principalName 已认证主体名
     * @return 成员视图列表
     */
    List<ProjectMemberView> listMembers(String projectId, String principalName);

    /**
     * 授予/添加项目成员：确保目标用户为空间 ACTIVE 成员，并写入 project 作用域角色绑定。
     *
     * @param projectId     项目 ID
     * @param request       请求体（username、roleCode、expiresAt 可空）
     * @param principalName 已认证主体名
     * @return 成员视图
     */
    ProjectMemberView grantMember(String projectId, MemberGrantRequestDto request, String principalName);

    /**
     * 调整项目成员角色：删除旧 project 作用域绑定并写入新绑定（同请求内完成）。
     *
     * @param projectId     项目 ID
     * @param userId        目标用户 ID
     * @param request       请求体（roleCode、expiresAt 可空）
     * @param principalName 已认证主体名
     * @return 成员视图
     */
    ProjectMemberView updateMember(String projectId, String userId, MemberUpdateRequestDto request,
            String principalName);

    /**
     * 移除项目成员：只删除 project 作用域绑定（保留 workspace 成员关系）；目标只有 workspace
     * 绑定时幂等返回 removed=false。
     *
     * @param projectId     项目 ID
     * @param userId        目标用户 ID
     * @param principalName 已认证主体名
     * @return 移除结果
     */
    MemberRemovalResponse removeMember(String projectId, String userId, String principalName);

    /**
     * 查询成员对项目生效的权限动作及来源角色/作用域；{@code actionCode} 非空时只返回该动作。
     *
     * @param projectId     项目 ID
     * @param userId        目标用户 ID
     * @param actionCode    权限码过滤（可空）
     * @param principalName 已认证主体名（本人或具备 member.manage）
     * @return 有效权限解释
     */
    EffectivePermissionsResponse effectivePermissions(String projectId, String userId, String actionCode,
            String principalName);
}
