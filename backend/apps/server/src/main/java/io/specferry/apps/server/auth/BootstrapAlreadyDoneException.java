package io.specferry.apps.server.auth;

/**
 * 实例已存在管理员，引导码不可再次兑换（docs/04 §1：初始化仅在尚无实例管理员时执行）。
 *
 * <p>映射为 409 {@code BOOTSTRAP_ALREADY_DONE}（见 {@code ApiError} 与 {@code GlobalExceptionHandler}）。
 */
public class BootstrapAlreadyDoneException extends RuntimeException {

    public BootstrapAlreadyDoneException(String message) {
        super(message);
    }
}
