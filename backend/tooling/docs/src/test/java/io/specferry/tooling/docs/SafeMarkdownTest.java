package io.specferry.tooling.docs;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * markdown 子集渲染器契约测试（docs/03 §4.1 渲染规则第 7 条）：
 * 支持语法正确产出、不支持语法降级为段落文本、注入内容一律转义、链接协议白名单。
 */
class SafeMarkdownTest {

    // ------------------------------------------------------------------
    // 支持的语法
    // ------------------------------------------------------------------

    @Test
    void rendersHeadingsParagraphsAndChineseText() {
        String html = SafeMarkdown.render("# 一级标题\n## 二级标题\n### 三级标题\n\n第一段中文。\n第二段续行。\n\n新段落。");

        assertThat(html).contains("<h1>一级标题</h1>");
        assertThat(html).contains("<h2>二级标题</h2>");
        assertThat(html).contains("<h3>三级标题</h3>");
        // 连续非空行合并为一个段落
        assertThat(html).contains("<p>第一段中文。\n第二段续行。</p>");
        assertThat(html).contains("<p>新段落。</p>");
        // 标题打断段落累积
        assertThat(html.indexOf("<h2>二")).isLessThan(html.indexOf("<p>第一段"));
    }

    @Test
    void rendersFencedCodeBlocksEscapingContent() {
        String html = SafeMarkdown.render("```xml\n<xml>值</xml>\n```");

        assertThat(html).contains("<pre><code class=\"language-xml\">&lt;xml&gt;值&lt;/xml&gt;</code></pre>");
        assertThat(html).doesNotContain("<xml>");

        // 无语言标注：不输出 class
        String plain = SafeMarkdown.render("```\nplain <text>\n```");
        assertThat(plain).contains("<pre><code>plain &lt;text&gt;</code></pre>");

        // 未闭合围栏：剩余内容降级为代码块，不报错
        String unclosed = SafeMarkdown.render("```bash\ncurl /orders");
        assertThat(unclosed).contains("<pre><code class=\"language-bash\">curl /orders</code></pre>");
    }

    @Test
    void rendersListBoldInlineCodeAndSuppressesInnerMarkup() {
        String html = SafeMarkdown.render("- 列表一\n- 列表二 **加粗** `code()`\n\n前缀 `<b>不是标签</b>` 和 `**不是粗体**` 后缀");

        assertThat(html).contains("<ul>\n<li>列表一</li>\n<li>列表二 <strong>加粗</strong> <code>code()</code></li>\n</ul>");
        // 行内码内部的其他标记一律按文本转义
        assertThat(html).contains("<code>&lt;b&gt;不是标签&lt;/b&gt;</code>");
        assertThat(html).contains("<code>**不是粗体**</code>");
        assertThat(html).doesNotContain("<b>");
    }

    // ------------------------------------------------------------------
    // 不支持语法降级
    // ------------------------------------------------------------------

    @Test
    void unsupportedSyntaxDegradesToParagraphText() {
        String html = SafeMarkdown.render("| 参数 | 位置 |\n|---|---|\n| id | path |\n\n  - 嵌套列表项\n\n1. 有序列表\n#### 四级标题");

        // 表格、嵌套列表、有序列表、四级标题均按段落纯文本降级，不报错
        assertThat(html).contains("| 参数 | 位置 |");
        assertThat(html).contains("|---|---|");
        assertThat(html).contains("- 嵌套列表项");
        assertThat(html).contains("1. 有序列表");
        assertThat(html).contains("#### 四级标题");
        assertThat(html).doesNotContain("<table>");
        assertThat(html).doesNotContain("<li>嵌套列表项");
        assertThat(html).doesNotContain("<h4>");
    }

    // ------------------------------------------------------------------
    // 注入防护
    // ------------------------------------------------------------------

    @Test
    void htmlAndSvgInjectionStaysText() {
        String html = SafeMarkdown.render("正文 <script>alert(1)</script> 与 <img src=x onerror=alert(1)> 与 <svg onload=alert(1)>");

        assertThat(html).contains("&lt;script&gt;alert(1)&lt;/script&gt;");
        assertThat(html).contains("&lt;img src=x onerror=alert(1)&gt;");
        assertThat(html).contains("&lt;svg onload=alert(1)&gt;");
        assertThat(html).doesNotContain("<script>");
        assertThat(html).doesNotContain("<img");
        assertThat(html).doesNotContain("<svg");
    }

    @Test
    void linkProtocolWhitelistControlsAnchors() {
        String html = SafeMarkdown.render("[官网](https://specferry.example.com/docs) 与 [坏链](javascript:alert(1)) 与 [其他](ftp://host/file)");

        // 白名单内：生成 <a>，href 转义并带 rel
        assertThat(html).contains("<a href=\"https://specferry.example.com/docs\" rel=\"noopener noreferrer\">官网</a>");
        // 白名单外（javascript:、ftp:）：不生成 <a>，整段按纯文本转义
        assertThat(html).doesNotContain("<a href=\"javascript:");
        assertThat(html).doesNotContain("<a href=\"ftp:");
        assertThat(html).contains("[坏链](javascript:alert(1))");
        assertThat(html).contains("[其他](ftp://host/file)");
    }

    // ------------------------------------------------------------------
    // 转义与边界
    // ------------------------------------------------------------------

    @Test
    void escapesAllReservedCharactersAndHandlesNull() {
        assertThat(SafeMarkdown.escapeHtml("a&b<c>d\"e'f")).isEqualTo("a&amp;b&lt;c&gt;d&quot;e&#39;f");

        assertThat(SafeMarkdown.render(null)).isEmpty();
        assertThat(SafeMarkdown.render("")).isEmpty();
        // 五个保留字符在正文里全部转义
        String html = SafeMarkdown.render("混合 & < > \" ' 字符");
        assertThat(html).contains("<p>混合 &amp; &lt; &gt; &quot; &#39; 字符</p>");
    }
}
