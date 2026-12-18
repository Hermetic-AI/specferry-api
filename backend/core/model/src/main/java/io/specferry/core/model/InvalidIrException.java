package io.specferry.core.model;

/**
 * IR 对象外层字段非法。{@code field} 是出错字段路径，{@code reason} 是面向开发者的原因说明；
 * 两者都进入 422 响应的字段错误，不携带内部细节。
 */
public class InvalidIrException extends RuntimeException {

    private final String field;
    private final String reason;

    public InvalidIrException(String field, String reason) {
        super("字段 " + field + " 无效: " + reason);
        this.field = field;
        this.reason = reason;
    }

    public String field() {
        return field;
    }

    public String reason() {
        return reason;
    }
}
