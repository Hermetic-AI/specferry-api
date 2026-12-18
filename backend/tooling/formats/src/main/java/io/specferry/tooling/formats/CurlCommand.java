package io.specferry.tooling.formats;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 单条 cURL 命令的解析模型（docs/03 §3.1「cURL · P0」）。
 *
 * <p>字段与 curl 语义一一对应：{@code headers} 保留重复与出现顺序；{@code query} 是
 * {@code -G} 时并入 URL 的参数（URL 自身携带的 query 串保留在 {@code url} 内原样不动）；
 * {@code body} 为 {@code -d} 系列拼接后的请求体，无请求体时为 {@code null}；
 * {@code formFields} 对应 {@code -F}，无字段时为空列表；{@code losses} 是导入损失清单
 * （损失码约定见 {@link CurlCodec}），永不为 null。
 *
 * <p>{@code method} 统一为大写字母；{@code query} 与 {@code body} 互斥
 * （curl -G 语义下数据只会出现在 query），同时出现属于非法构造。
 *
 * @param method     HTTP 方法，大写字母组成
 * @param url        请求 URL，可含模板占位（如 {{baseUrl}}），原样保留
 * @param headers    头列表，保留重复与顺序
 * @param query      -G 并入的 query 参数，按出现顺序
 * @param body       请求体，无请求体为 null
 * @param formFields multipart 表单字段，无字段为空列表
 * @param losses     导入损失清单
 */
public record CurlCommand(
        String method,
        String url,
        List<Header> headers,
        List<NameValuePair> query,
        String body,
        List<NameValuePair> formFields,
        List<ImportLoss> losses) {

    /** method 的合法形态：大写字母组成（curl 的 -X 值在本包统一归一为大写）。 */
    private static final Pattern METHOD_PATTERN = Pattern.compile("[A-Z]+");

    public CurlCommand {
        Objects.requireNonNull(method, "method must not be null");
        Objects.requireNonNull(url, "url must not be null");
        Objects.requireNonNull(headers, "headers must not be null");
        Objects.requireNonNull(query, "query must not be null");
        Objects.requireNonNull(formFields, "formFields must not be null");
        Objects.requireNonNull(losses, "losses must not be null");
        if (!METHOD_PATTERN.matcher(method).matches()) {
            throw new IllegalArgumentException("method 必须是大写字母组成的方法名: " + method);
        }
        if (url.isBlank()) {
            throw new IllegalArgumentException("url 不能为空白");
        }
        if (url.indexOf('\r') >= 0 || url.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("url 不允许包含换行");
        }
        if (body != null && !query.isEmpty()) {
            throw new IllegalArgumentException("query 与 body 互斥（-G 语义下数据只出现在 query）");
        }
        headers = List.copyOf(headers);
        query = List.copyOf(query);
        formFields = List.copyOf(formFields);
        losses = List.copyOf(losses);
    }

    /** 是否等价于 curl 的默认 GET 请求（渲染时可省略 -X，由 curl 自身推断）。 */
    public boolean isPlainGet() {
        return "GET".equals(method) && body == null && formFields.isEmpty();
    }
}
