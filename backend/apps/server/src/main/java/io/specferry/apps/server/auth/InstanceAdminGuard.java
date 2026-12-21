package io.specferry.apps.server.auth;

import io.specferry.core.model.ObjectId;

/**
 * 平台管理员判定端口（docs/24 §4.2）。平台管理员是管理面身份：能管理全部账号、空间与角色，
 * 查看全部审计日志；{@code JdbcPolicyProvider} 不认识它，读项目内容仍需项目角色。
 */
public interface InstanceAdminGuard {

    /** 该账号当前是否为启用的平台管理员。 */
    boolean isAdmin(ObjectId userId);

    /**
     * 要求当前主体是平台管理员，否则拒绝：拒绝写一条 {@code DENY / PLATFORM_ADMIN_REQUIRED}
     * 审计后抛 {@code AccessDeniedException}，由安全链统一为 403。
     */
    void require(ObjectId userId);
}
