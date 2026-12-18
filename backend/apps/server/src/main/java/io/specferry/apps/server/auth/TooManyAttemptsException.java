package io.specferry.apps.server.auth;

/**
 * 登录失败限速触发：同一用户名在滑动窗口内失败次数达到上限后被锁定（docs/04 §3：限速）。
 *
 * <p>映射为 429 {@code TOO_MANY_ATTEMPTS}（见 {@code ApiError} 与 {@code GlobalExceptionHandler}）。
 */
public class TooManyAttemptsException extends RuntimeException {

    public TooManyAttemptsException(String message) {
        super(message);
    }
}
