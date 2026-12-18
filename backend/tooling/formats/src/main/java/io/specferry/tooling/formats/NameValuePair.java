package io.specferry.tooling.formats;

import java.util.Objects;

/**
 * {@code name=value} 形态的键值对（cURL 命令模型的 query 参数与 multipart 表单字段，docs/03 §3.1）。
 *
 * <p>渲染约定是单 token 的 {@code name=value}（{@code -G} 时经 {@code -d} 并入 query，
 * {@code -F} 时作为表单字段）。为保证 render → parse 往返可逆：名称不允许包含
 * {@code =}（取值分隔符）、{@code &}（query 分隔符）与换行；值可以包含 {@code =}
 * （解析只在第一个 {@code =} 处切分）与换行（引号内的字面换行），由 {@link CurlCodec#render}
 * 在 query 场景额外拦截 {@code &}。
 *
 * @param name  名称，非空且不含 =、&、换行
 * @param value 值，可为空串，可含 = 与换行，不含 &
 */
public record NameValuePair(String name, String value) {

    public NameValuePair {
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(value, "value must not be null");
        if (name.isBlank()) {
            throw new IllegalArgumentException("键值对名称不能为空白");
        }
        if (name.indexOf('=') >= 0 || name.indexOf('&') >= 0) {
            throw new IllegalArgumentException("键值对名称不能包含 = 或 &（破坏往返可逆）: " + name);
        }
        if (name.indexOf('\r') >= 0 || name.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("键值对名称不允许包含换行: " + name);
        }
        if (value.indexOf('&') >= 0) {
            throw new IllegalArgumentException("键值对值不能包含 &（破坏往返可逆）: " + value);
        }
    }

    /** 渲染为 {@code name=value} 形态。 */
    public String toFlagValue() {
        return name + "=" + value;
    }
}
