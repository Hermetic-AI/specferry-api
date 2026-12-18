package io.specferry.apps.server.service;

/**
 * 变更提交的输入非法（docs/01 §4：输入无效 422）。
 *
 * <p>{@code field} 是出错字段的路径（如 {@code changes[0].object.irVersion}），作为 422 响应体
 * {@code errors} 里的单条字段错误返回；{@code message} 面向调用方，不携带内部细节。
 */
public class ChangeValidationException extends RuntimeException {

    private final String field;

    public ChangeValidationException(String field, String message) {
        super(message);
        this.field = field;
    }

    /** 出错字段的路径。 */
    public String field() {
        return field;
    }
}
