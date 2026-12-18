package io.specferry.apps.server.auth;

/**
 * 引导码无效、已过期或已被使用（docs/04 §1：一次性、短期、兑换后失效）。
 *
 * <p>映射为 401 {@code UNAUTHENTICATED}（见 {@code GlobalExceptionHandler}），响应体不区分具体原因。
 */
public class BootstrapCodeInvalidException extends RuntimeException {

    public BootstrapCodeInvalidException(String message) {
        super(message);
    }
}
