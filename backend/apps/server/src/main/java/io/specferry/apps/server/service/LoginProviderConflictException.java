package io.specferry.apps.server.service;

/**
 * 登录方式冲突（docs/25 §4.3）：标识重复、已有绑定账号时删除、由部署配置维护（FILE）的登录方式
 * 被修改或删除。409 语义，由 {@code GlobalExceptionHandler} 统一映射。
 */
public class LoginProviderConflictException extends RuntimeException {

    public LoginProviderConflictException(String message) {
        super(message);
    }
}
