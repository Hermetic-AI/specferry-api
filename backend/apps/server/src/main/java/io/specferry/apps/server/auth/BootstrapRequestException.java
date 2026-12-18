package io.specferry.apps.server.auth;

/**
 * 引导请求的业务校验失败（如登录名已存在），映射为 422 {@code VALIDATION_FAILED} 并携带字段路径。
 */
public class BootstrapRequestException extends RuntimeException {

    private final String field;

    public BootstrapRequestException(String field, String message) {
        super(message);
        this.field = field;
    }

    /** 出错字段的路径。 */
    public String field() {
        return field;
    }
}
