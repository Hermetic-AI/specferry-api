package io.specferry.tooling.docs;

import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * 固定 revision 的文档视图（docs/03 §4.1：固定 revision → DocView）。
 *
 * <p>{@code sections} 已按 orderKey 升序（同 orderKey 按 id 字典序）排好，构造时做防御性
 * 不可变拷贝；时间戳来自渲染器注入的 {@link java.time.Clock}，同一输入两次渲染逐字节一致。
 *
 * @param title          站点标题（settings.title 优先，缺省回落 siteTitle）
 * @param generatedAtUtc 生成时间，ISO-8601 UTC（秒级截断，如 {@code 2026-12-16T08:00:00Z}）
 * @param sourceRev      渲染所用的固定 revision
 * @param sections       有序文档节
 */
public record DocView(String title, String generatedAtUtc, String sourceRev, List<DocSection> sections) {

    public DocView {
        Objects.requireNonNull(title, "title must not be null");
        Objects.requireNonNull(generatedAtUtc, "generatedAtUtc must not be null");
        Objects.requireNonNull(sourceRev, "sourceRev must not be null");
        Objects.requireNonNull(sections, "sections must not be null");
        sections = List.copyOf(sections);
    }

    @Override
    public List<DocSection> sections() {
        return Collections.unmodifiableList(sections);
    }
}
