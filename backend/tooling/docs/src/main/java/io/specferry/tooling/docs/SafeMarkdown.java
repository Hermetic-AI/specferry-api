package io.specferry.tooling.docs;

import java.util.ArrayList;
import java.util.List;

/**
 * 自实现 markdown 子集渲染器（docs/03 §4.1：禁原生 HTML、链接协议白名单、全量转义）。
 *
 * <p><b>支持的语法</b>（docs/03 §4.1 渲染规则第 7 条的 P0 范围）：
 * <ul>
 *   <li>{@code #} / {@code ##} / {@code ###} 标题（行首，后接空格）；</li>
 *   <li>段落（连续非空行合并为一个 {@code <p>}）；</li>
 *   <li>``` 围栏代码块（首行语言标注原样转义输出，围栏内内容全量转义）；</li>
 *   <li>{@code - } 无序列表（连续列表行合并为一个 {@code <ul>}）；</li>
 *   <li>行内 {@code **粗体**} 与 `` `行内码` ``；</li>
 *   <li>行内链接 {@code [文本](URL)}，URL 仅放行 http/https/mailto 协议。</li>
 * </ul>
 *
 * <p><b>安全约束</b>：所有文本经 {@link #escapeHtml}（{@code & < > " '} 全转义），
 * 原生 HTML 与 SVG 一律以文本出现；协议白名单之外的链接（如 {@code javascript:}）不生成
 * {@code <a>}，整段按纯文本转义。不支持的语法（表格、嵌套列表、有序列表、#### 以上标题等）
 * 降级为段落文本，不报错。渲染无状态、确定：同一输入两次输出逐字节一致。
 */
public final class SafeMarkdown {

    private static final String FENCE_MARKER = "```";
    private static final String BOLD_MARKER = "**";
    private static final String LIST_MARKER = "- ";
    private static final String HEADING_1_MARKER = "# ";
    private static final String HEADING_2_MARKER = "## ";
    private static final String HEADING_3_MARKER = "### ";

    private static final String LANGUAGE_CLASS_PREFIX = "language-";
    private static final String LINK_REL = "noopener noreferrer";

    /** 链接协议白名单（docs/03 §4.1：http/https/mailto 之外一律不生成 &lt;a&gt;）。 */
    private static final String SCHEME_HTTP = "http://";
    private static final String SCHEME_HTTPS = "https://";
    private static final String SCHEME_MAILTO = "mailto:";

    private static final String CR_LF = "\r\n";
    private static final String CR = "\r";
    private static final char LF = '\n';

    private SafeMarkdown() {
    }

    /**
     * 渲染 markdown 子集为 HTML 片段。null 输入按空串处理（payload 缺字段时渲染不抛异常）。
     *
     * @param markdown markdown 源文本
     * @return 安全 HTML 片段（块级元素间以换行分隔）
     */
    public static String render(String markdown) {
        if (markdown == null || markdown.isEmpty()) {
            return "";
        }
        String normalized = markdown.replace(CR_LF, "\n").replace(CR, "\n");
        String[] lines = normalized.split("\n", -1);
        StringBuilder out = new StringBuilder(normalized.length());
        List<String> paragraphLines = new ArrayList<>();
        int i = 0;
        while (i < lines.length) {
            String line = lines[i];
            if (line.startsWith(FENCE_MARKER)) {
                flushParagraph(out, paragraphLines);
                i = renderFence(lines, i, out);
            } else if (line.startsWith(HEADING_3_MARKER)) {
                flushParagraph(out, paragraphLines);
                out.append("<h3>").append(renderInline(line.substring(HEADING_3_MARKER.length()).trim())).append("</h3>\n");
                i++;
            } else if (line.startsWith(HEADING_2_MARKER)) {
                flushParagraph(out, paragraphLines);
                out.append("<h2>").append(renderInline(line.substring(HEADING_2_MARKER.length()).trim())).append("</h2>\n");
                i++;
            } else if (line.startsWith(HEADING_1_MARKER)) {
                flushParagraph(out, paragraphLines);
                out.append("<h1>").append(renderInline(line.substring(HEADING_1_MARKER.length()).trim())).append("</h1>\n");
                i++;
            } else if (line.startsWith(LIST_MARKER)) {
                flushParagraph(out, paragraphLines);
                out.append("<ul>\n");
                while (i < lines.length && lines[i].startsWith(LIST_MARKER)) {
                    out.append("<li>").append(renderInline(lines[i].substring(LIST_MARKER.length()).trim())).append("</li>\n");
                    i++;
                }
                out.append("</ul>\n");
            } else if (line.isBlank()) {
                flushParagraph(out, paragraphLines);
                i++;
            } else {
                paragraphLines.add(line);
                i++;
            }
        }
        flushParagraph(out, paragraphLines);
        return out.toString();
    }

    /** HTML 全量转义：{@code & < > " '} → 具名/数字实体（docs/03 §4.1 全转义要求）。 */
    public static String escapeHtml(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            switch (text.charAt(i)) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(text.charAt(i));
            }
        }
        return out.toString();
    }

    // ------------------------------------------------------------------
    // 块级渲染
    // ------------------------------------------------------------------

    /** 从 {@code start} 行渲染围栏代码块，返回下一未处理行号（未闭合时读到结尾）。 */
    private static int renderFence(String[] lines, int start, StringBuilder out) {
        String language = lines[start].substring(FENCE_MARKER.length()).trim();
        StringBuilder code = new StringBuilder();
        int i = start + 1;
        while (i < lines.length) {
            if (lines[i].trim().equals(FENCE_MARKER)) {
                i++;
                break;
            }
            if (code.length() > 0) {
                code.append(LF);
            }
            code.append(lines[i]);
            i++;
        }
        out.append("<pre><code");
        if (!language.isEmpty()) {
            // 语言标注原样转义输出（docs/03 §4.1）
            out.append(" class=\"").append(LANGUAGE_CLASS_PREFIX).append(escapeHtml(language)).append("\"");
        }
        out.append(">").append(escapeHtml(code.toString())).append("</code></pre>\n");
        return i;
    }

    private static void flushParagraph(StringBuilder out, List<String> paragraphLines) {
        if (paragraphLines.isEmpty()) {
            return;
        }
        out.append("<p>");
        for (int i = 0; i < paragraphLines.size(); i++) {
            if (i > 0) {
                out.append(LF);
            }
            out.append(renderInline(paragraphLines.get(i)));
        }
        out.append("</p>\n");
        paragraphLines.clear();
    }

    // ------------------------------------------------------------------
    // 行内渲染：`行内码`、**粗体**、[文本](URL)（协议白名单）
    // ------------------------------------------------------------------

    private static String renderInline(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        int i = 0;
        int length = raw.length();
        while (i < length) {
            char c = raw.charAt(i);
            if (c == '`') {
                int close = raw.indexOf('`', i + 1);
                if (close > i + 1) {
                    out.append("<code>").append(escapeHtml(raw.substring(i + 1, close))).append("</code>");
                    i = close + 1;
                } else {
                    out.append('`');
                    i++;
                }
            } else if (raw.startsWith(BOLD_MARKER, i)) {
                int close = raw.indexOf(BOLD_MARKER, i + BOLD_MARKER.length());
                if (close >= 0 && close > i + BOLD_MARKER.length()) {
                    out.append("<strong>").append(escapeHtml(raw.substring(i + BOLD_MARKER.length(), close))).append("</strong>");
                    i = close + BOLD_MARKER.length();
                } else {
                    out.append(BOLD_MARKER);
                    i += BOLD_MARKER.length();
                }
            } else if (c == '[') {
                LinkMatch match = matchLink(raw, i);
                if (match == null) {
                    out.append('[');
                    i++;
                } else if (isAllowedHref(match.href())) {
                    out.append("<a href=\"").append(escapeHtml(match.href())).append("\" rel=\"").append(LINK_REL).append("\">")
                            .append(escapeHtml(match.text())).append("</a>");
                    i = match.end();
                } else {
                    // 白名单之外：整段按纯文本转义，不生成 <a>
                    out.append(escapeHtml(raw.substring(i, match.end())));
                    i = match.end();
                }
            } else {
                int next = i;
                while (next < length) {
                    char d = raw.charAt(next);
                    if (d == '`' || d == '[' || raw.startsWith(BOLD_MARKER, next)) {
                        break;
                    }
                    next++;
                }
                out.append(escapeHtml(raw.substring(i, next)));
                i = next;
            }
        }
        return out.toString();
    }

    /**
     * 尝试从 {@code start}（须为 {@code '['}）匹配 {@code [text](href)}。
     * 文本不允许嵌套方括号，href 不允许空白；不满足时返回 null（降级为纯文本）。
     */
    private static LinkMatch matchLink(String raw, int start) {
        int textEnd = raw.indexOf(']', start + 1);
        if (textEnd < 0 || textEnd + 1 >= raw.length() || raw.charAt(textEnd + 1) != '(') {
            return null;
        }
        int hrefEnd = raw.indexOf(')', textEnd + 2);
        if (hrefEnd < 0) {
            return null;
        }
        String href = raw.substring(textEnd + 2, hrefEnd);
        if (href.isEmpty() || containsWhitespace(href)) {
            return null;
        }
        return new LinkMatch(raw.substring(start + 1, textEnd), href, hrefEnd + 1);
    }

    private static boolean containsWhitespace(String href) {
        for (int i = 0; i < href.length(); i++) {
            if (Character.isWhitespace(href.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /** 协议白名单判断（大小写不敏感）。 */
    private static boolean isAllowedHref(String href) {
        String lowered = href.toLowerCase(java.util.Locale.ROOT);
        return lowered.startsWith(SCHEME_HTTP) || lowered.startsWith(SCHEME_HTTPS) || lowered.startsWith(SCHEME_MAILTO);
    }

    /** 行内链接匹配结果。 */
    private record LinkMatch(String text, String href, int end) {
    }
}
