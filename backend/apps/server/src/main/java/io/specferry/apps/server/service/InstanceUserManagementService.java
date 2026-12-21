package io.specferry.apps.server.service;

import io.specferry.core.model.ObjectId;

import java.util.List;

/**
 * 平台账号管理（docs/24 §4.3 第一批）。全部接口要求平台管理员；授权在 Controller 层经
 * {@code InstanceAdminGuard.require} 统一把关，业务保护（不能对自己、最后一个平台管理员）
 * 在实现层执行。账号只有停用与启用，没有删除；临时密码只返回一次。
 */
public interface InstanceUserManagementService {

    /** 概览计数（docs/24 §3「概览」）。 */
    Overview overview();

    /** 分页列表，带空间角色、项目专属角色摘要与最近登录时间。 */
    Page list(String query, String state, Boolean instanceAdmin, int page, int size);

    /** 新建账号；不传密码时生成临时密码并在返回值里带回（只出现一次）。 */
    CreatedUser create(Create command, ObjectId actorId);

    /** 修改显示名、联系邮箱。 */
    AdminUserView update(ObjectId userId, Update command, ObjectId actorId);

    /** 停用或启用。停用立即下线并保留全部数据与授权。 */
    void changeState(ObjectId userId, String state, ObjectId actorId);

    /** 重置密码：生成临时密码，置首登强制改密，撤销全部会话。返回临时密码。 */
    String resetPassword(ObjectId userId, ObjectId actorId);

    /** 强制下线全部会话。返回撤销数量。 */
    long revokeSessions(ObjectId userId, ObjectId actorId);

    /** 授予平台管理员。 */
    void grantInstanceAdmin(ObjectId userId, ObjectId actorId);

    /** 取消平台管理员。最后一个启用的平台管理员不能被取消。 */
    void revokeInstanceAdmin(ObjectId userId, ObjectId actorId);

    /** 概览计数。 */
    record Overview(long users, long active, long disabled, long instanceAdmins,
            long mustChangePassword, long spaces) {
    }

    /** 空间角色摘要。个人空间（slug 以 personal- 开头）由前端折叠为计数。 */
    record SpaceSummary(String workspaceId, String name, String slug, boolean personal, List<String> spaceRoles) {
    }

    /** 项目专属角色摘要。 */
    record ProjectRoleSummary(String projectId, String name, String workspaceId, String role) {
    }

    /** 账号视图（列表与详情共用）。角色返回编码，中文名由前端按权限清单映射。 */
    record AdminUserView(String userId, String username, String displayName, String state, String contactEmail,
            boolean instanceAdmin, boolean mustChangePassword, String lastLoginAt,
            List<SpaceSummary> spaces, List<ProjectRoleSummary> projectRoles) {
    }

    /** 分页结果。 */
    record Page(List<AdminUserView> users, long total, int page, int size) {
    }

    /** 新建账号入参。workspaceId 可选：给了就把账号加入该空间，并按两字段授予角色（docs/24 §4.3 第二批）。 */
    record Create(String username, String displayName, String contactEmail, String password,
            Boolean instanceAdmin, String workspaceId, String spaceRole, String projectRole) {
    }

    /** 修改资料入参。 */
    record Update(String displayName, String contactEmail) {
    }

    /** 新建账号返回：临时密码只在响应里出现一次。 */
    record CreatedUser(AdminUserView user, String temporaryPassword) {
    }
}
