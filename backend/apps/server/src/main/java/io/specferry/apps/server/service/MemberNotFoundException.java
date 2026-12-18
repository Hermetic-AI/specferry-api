package io.specferry.apps.server.service;

/**
 * 成员不存在：项目成员管理操作的目标用户不存在（404）。
 */
public class MemberNotFoundException extends RuntimeException {

    public MemberNotFoundException(String message) {
        super(message);
    }
}
