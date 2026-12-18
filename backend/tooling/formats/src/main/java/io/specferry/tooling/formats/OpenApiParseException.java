package io.specferry.tooling.formats;

/**
 * 源文档无法按 OpenAPI 3.x 解析（docs/03 §3 的 validate 语义：阻断导入的结构性错误）。
 *
 * <p>覆盖：非法 JSON/YAML、根不是对象、缺少 {@code openapi} 字段、版本不是 3.x、
 * 缺少 {@code info.title} 或 {@code paths} 等 OpenAPI 3.x 必需结构。继承
 * {@link IllegalArgumentException}，便于调用方按统一的参数异常处理。
 *
 * <p>与 {@link ImportLoss} 的区别：损失是「可导入但有降级」，本异常是「不可导入」。
 */
public class OpenApiParseException extends IllegalArgumentException {

    /** 源文档中的定位指针（JSON Pointer 风格），整体失败时为空串。 */
    private final String pointer;

    public OpenApiParseException(String pointer, String message) {
        super(pointer == null || pointer.isEmpty() ? message : "OpenAPI 文档无法导入（" + pointer + "）: " + message);
        this.pointer = pointer == null ? "" : pointer;
    }

    public OpenApiParseException(String message) {
        this("", message);
    }

    /** 源文档中的定位指针（JSON Pointer 风格）。 */
    public String pointer() {
        return pointer;
    }
}
