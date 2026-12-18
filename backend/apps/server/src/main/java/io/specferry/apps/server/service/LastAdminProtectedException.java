package io.specferry.apps.server.service;

/**
 * 最后一个管理员保护：操作会使项目/空间失去最后一个拥有 admin 角色或 member.manage 的有效绑定
 * （409 LAST_ADMIN_PROTECTED）。
 */
public class LastAdminProtectedException extends RuntimeException {

    public LastAdminProtectedException(String message) {
        super(message);
    }
}
