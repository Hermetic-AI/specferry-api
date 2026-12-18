package io.specferry.tooling.formats;

import java.util.Objects;

/**
 * HTTP 头键值对（cURL 命令模型，docs/03 §3.1「cURL · P0」）。
 *
 * <p>保留重复与出现顺序。名称与值均不允许包含换行（防头注入），名称不允许包含冒号
 * （冒号是 {@code -H} 取值的分隔符，保证 render → parse 往返可逆）。值为空串表示
 * {@code -H "Name;"} / {@code -H "Name:"} 形态的空值头。
 *
 * @param name  头名称，非空且不含冒号与换行
 * @param value 头值，可为空串，不含换行
 */
public record Header(String name, String value) {

    public Header {
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(value, "value must not be null");
        if (name.isBlank()) {
            throw new IllegalArgumentException("header 名称不能为空白");
        }
        if (name.indexOf(':') >= 0) {
            throw new IllegalArgumentException("header 名称不能包含冒号: " + name);
        }
        if (containsLineBreak(name) || containsLineBreak(value)) {
            throw new IllegalArgumentException("header 不允许包含换行: " + name);
        }
    }

    /** 渲染为 {@code -H} 的取值形态：值为空时是 {@code "Name:"}，否则 {@code "Name: value"}。 */
    public String toFlagValue() {
        return value.isEmpty() ? name + ":" : name + ": " + value;
    }

    private static boolean containsLineBreak(String text) {
        return text.indexOf('\r') >= 0 || text.indexOf('\n') >= 0;
    }
}
