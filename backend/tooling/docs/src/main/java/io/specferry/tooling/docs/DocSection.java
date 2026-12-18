package io.specferry.tooling.docs;

import java.util.Objects;

/**
 * 单节文档：按 orderKey 排序后由服务端直接写入 doc.json / index.html（docs/03 §4.1 同一渲染模型）。
 *
 * <p>{@code bodyHtml} 由本模块的安全渲染器产出：输入一律 HTML 转义、禁原生 HTML 与 SVG、
 * 链接协议白名单（http/https/mailto），服务端可整段信任输出。目录锚点为 {@code sec-} +
 * 对象短 ID（id 前 8 位），与 {@link DocViewBuilder#anchorId(String)} 一致。
 *
 * @param objectId 对象身份（UUID v4 规范字符串）
 * @param kind     对象种类编码（小写，与文件格式一致，如 {@code operation}）
 * @param parentId 父目录 ID 字符串，根目录与 synthesized 节为 null
 * @param orderKey 同级排序键（原样透传）
 * @param title    展示标题（已按取值优先级解析，如 operation 取 manual.summary）
 * @param bodyHtml 该节的正文 HTML（folder 为空串；不含节标题与外层 section 标签）
 */
public record DocSection(String objectId, String kind, String parentId, String orderKey, String title, String bodyHtml) {

    public DocSection {
        Objects.requireNonNull(objectId, "objectId must not be null");
        Objects.requireNonNull(kind, "kind must not be null");
        Objects.requireNonNull(orderKey, "orderKey must not be null");
        Objects.requireNonNull(title, "title must not be null");
        Objects.requireNonNull(bodyHtml, "bodyHtml must not be null");
    }
}
