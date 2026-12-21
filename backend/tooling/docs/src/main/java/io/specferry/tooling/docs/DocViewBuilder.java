package io.specferry.tooling.docs;

import com.fasterxml.jackson.databind.JsonNode;
import io.specferry.core.model.CanonicalJson;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.revision.StoredObject;

import java.time.Clock;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * {@link DocRenderer} 的无状态默认实现（docs/03 §4.1 渲染规则第 1–7 条的落地）。
 *
 * <p><b>目录与排序</b>：sections 按 orderKey 升序（字典序），同 orderKey 按 id 字典序；
 * 标题取值优先级为 operation→manual.summary、schema/folder→name、document→payload.title，
 * 缺失时以「kind 编码 + 短 ID（id 前 8 位）」兜底；锚点 {@link #anchorId(String)} = {@code sec-}
 * + 短 ID。产生 section 的种类：operation、schema、document、folder、settings（仅「环境」小节），
 * 其余种类（environment/example/test/scenario/asset 等）P0 不渲染。
 *
 * <p><b>settings</b>：不产生常规 section；首个（排序后）settings 的 title 进 {@link DocView#title()}
 * （缺省回落 siteTitle），servers 非空时生成一个「环境」小节（沿用该 settings 的
 * objectId/orderKey 参与排序）。
 *
 * <p><b>安全</b>：正文一律经 {@link SafeMarkdown} 或 {@link SafeMarkdown#escapeHtml} 全量转义；
 * execution.authRef 只显示占位文本，绝不回显引用名或任何密钥形态；extensions/provenance 等
 * 未列入渲染规则的字段一律不读。
 *
 * <p><b>确定性</b>：响应状态码与 content 类型先排序再输出；生成时间取注入
 * {@link Clock} 的当前值（秒级截断，ISO-8601 UTC）。同一输入 + 同一 Clock，两次
 * {@link #render} 与 {@link #renderIndexHtml} 输出逐字节一致。
 */
public class DocViewBuilder implements DocRenderer {

    /** 目录锚点前缀，后接对象短 ID（id 前 8 位）。 */
    public static final String ANCHOR_PREFIX = "sec-";

    /** 对象短 ID 长度（docs/03 §4.1：标题锚点附短 ID）。 */
    public static final int SHORT_ID_LENGTH = 8;

    /** 「环境」小节标题（settings.servers 列表）。 */
    public static final String ENVIRONMENT_SECTION_TITLE = "环境";

    /** 认证占位文本：authRef 一律显示为占位，绝不出现真实密钥或引用名。 */
    public static final String AUTH_REF_PLACEHOLDER = "已配置（凭据引用以占位符代替，不在文档中显示）";

    private static final String SITE_TITLE_DEFAULT = "";

    // payload 键（docs/01 §2 各 kind 的 payload 约定）
    private static final String KEY_TITLE = "title";
    private static final String KEY_NAME = "name";
    private static final String KEY_BODY = "body";
    private static final String KEY_BODY_ALIAS_MARKDOWN = "markdown";
    private static final String KEY_BODY_ALIAS_DESCRIPTION = "description";
    private static final String KEY_MANUAL = "manual";
    private static final String KEY_SUMMARY = "summary";
    private static final String KEY_DESCRIPTION = "description";
    private static final String KEY_CONTRACT = "contract";
    private static final String KEY_METHOD = "method";
    private static final String KEY_PATH = "path";
    private static final String KEY_PARAMETERS = "parameters";
    private static final String KEY_RESPONSES = "responses";
    private static final String KEY_EXECUTION = "execution";
    private static final String KEY_AUTH_REF = "authRef";
    private static final String KEY_PATH_VALUES = "pathValues";
    private static final String KEY_SCHEMA = "schema";
    private static final String KEY_SERVERS = "servers";
    private static final String KEY_PARAM_IN = "in";
    private static final String KEY_PARAM_NAME = "name";
    private static final String KEY_PARAM_SCHEMA = "schema";
    private static final String KEY_PARAM_TYPE = "type";
    private static final String KEY_PARAM_EXAMPLE = "example";
    private static final String KEY_PARAM_REQUIRED = "required";
    private static final String KEY_RESPONSE_CONTENT = "content";
    private static final String KEY_SERVER_URL = "url";
    private static final String KEY_SERVER_DESCRIPTION = "description";

    // HTML 片段常量（避免魔法字符串）
    private static final String H3_PARAMS = "<h3>参数</h3>\n";
    private static final String H3_RESPONSES = "<h3>响应</h3>\n";
    private static final String H3_AUTH = "<h3>认证方式</h3>\n";
    private static final String PARAM_TABLE_HEAD =
            "<table class=\"doc-params\"><thead><tr><th>位置</th><th>名称</th><th>类型</th>"
                    + "<th>必填</th><th>示例</th></tr></thead><tbody>\n";
    private static final String PARAM_TABLE_TAIL = "</tbody></table>\n";
    private static final String RESPONSES_LIST_HEAD = "<ul class=\"doc-responses\">\n";
    private static final String SERVERS_LIST_HEAD = "<ul class=\"doc-servers\">\n";
    private static final String LIST_TAIL = "</ul>\n";
    private static final String CODE_BLOCK_TEMPLATE = "<pre><code%s>%s</code></pre>\n";
    private static final String LANGUAGE_ATTR_TEMPLATE = " class=\"language-%s\"";
    private static final String LANGUAGE_HTTP = "http";
    private static final String LANGUAGE_JSON = "json";
    private static final String ENDPOINT_LANGUAGE_ATTR = " class=\"language-http\"";

    private static final String REQUIRED_YES = "是";
    private static final String REQUIRED_NO = "否";
    private static final String FIELD_SEPARATOR = " · ";
    private static final String METHOD_PATH_SEPARATOR = " ";
    private static final String CONTENT_TYPE_SEPARATOR = "、";
    private static final String FALLBACK_TITLE_SEPARATOR = " ";
    private static final String EMPTY_CELL = "";

    // 整页 HTML 骨架常量
    private static final String HTML_DOCTYPE = "<!DOCTYPE html>\n";
    private static final String HTML_LANG = "zh-CN";
    private static final String HTML_META_UTF8 = "<meta charset=\"UTF-8\">\n";
    private static final String META_SOURCE_REV_PREFIX = "来源版本：rev ";
    private static final String META_GENERATED_PREFIX = " · 生成时间：";
    private static final String CSS =
            "body{font-family:system-ui,-apple-system,sans-serif;margin:0 auto;max-width:60rem;"
                    + "padding:0 1rem;line-height:1.6;color:#1f2933}\n"
                    + ".doc-toc{background:#f5f7fa;border:1px solid #d9e2ec;border-radius:4px;padding:.5rem 1rem}\n"
                    + ".doc-toc-list{margin:.5rem 0 0 1.2rem;padding:0}\n"
                    + ".doc-section{margin-top:2rem}\n"
                    + ".doc-short-id{color:#6b7280;font-size:.85em;font-family:ui-monospace,monospace;font-weight:normal}\n"
                    + "pre{background:#0f172a;color:#e2e8f0;padding:.8rem;border-radius:4px;overflow:auto}\n"
                    + "code{font-family:ui-monospace,SFMono-Regular,monospace}\n"
                    + "pre code{background:transparent;color:inherit;padding:0}\n"
                    + "table{border-collapse:collapse;width:100%}\n"
                    + "th,td{border:1px solid #d9e2ec;padding:.35rem .6rem;text-align:left;vertical-align:top}\n";

    /** 同级排序：orderKey 字典序优先，同 orderKey 按 id 字典序（docs/03 §4.1）。 */
    private static final Comparator<StoredObject> OBJECT_ORDER =
            Comparator.comparing(StoredObject::orderKey).thenComparing(o -> o.id().value());

    private static final Comparator<DocSection> SECTION_ORDER =
            Comparator.comparing(DocSection::orderKey).thenComparing(DocSection::objectId);

    /** generatedAtUtc 写法：ISO-8601 UTC（{@code Instant.toString()} 语义，秒级 instant 恒为 {@code yyyy-MM-ddTHH:mm:ssZ}）。 */
    private static final DateTimeFormatter ISO_UTC = DateTimeFormatter.ISO_INSTANT;

    private final Clock clock;

    /** 生产用：使用系统 UTC 时钟生成 generatedAtUtc。 */
    public DocViewBuilder() {
        this(Clock.systemUTC());
    }

    /**
     * 测试/离线复现用：注入固定时钟以获得确定的 generatedAtUtc。
     *
     * @param clock 生成时间来源（不得为 null）
     */
    public DocViewBuilder(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public DocView render(List<StoredObject> objects, long rev, String siteTitle) {
        Objects.requireNonNull(objects, "objects must not be null");
        for (StoredObject object : objects) {
            Objects.requireNonNull(object, "objects 含 null 元素");
        }
        List<StoredObject> sorted = objects.stream().sorted(OBJECT_ORDER).toList();
        SchemaFields fields = new SchemaFields(sorted);

        List<DocSection> sections = new ArrayList<>(sorted.size());
        StoredObject settings = null;
        for (StoredObject object : sorted) {
            if (object.kind() == ObjectKind.SETTINGS) {
                // docs/01 §2：settings 是单例；畸形输入出现多个时取排序后第一个，其余忽略
                if (settings == null) {
                    settings = object;
                    appendEnvironmentSection(sections, object);
                }
                continue;
            }
            switch (object.kind()) {
                case FOLDER -> sections.add(new DocSection(object.id().value(), object.kind().code(),
                        parentIdText(object), object.orderKey(), folderTitle(object), EMPTY_CELL));
                case OPERATION -> sections.add(new DocSection(object.id().value(), object.kind().code(),
                        parentIdText(object), object.orderKey(), operationTitle(object), operationBody(object, fields)));
                case SCHEMA -> sections.add(new DocSection(object.id().value(), object.kind().code(),
                        parentIdText(object), object.orderKey(), schemaTitle(object), schemaBody(object)));
                case DOCUMENT -> sections.add(new DocSection(object.id().value(), object.kind().code(),
                        parentIdText(object), object.orderKey(), documentTitle(object), documentBody(object)));
                // environment/example/test/scenario/asset 等其余种类 P0 不产生 section
                default -> {
                }
            }
        }
        sections.sort(SECTION_ORDER);

        String title = settingsTitle(settings);
        if (title == null) {
            title = siteTitle == null ? SITE_TITLE_DEFAULT : siteTitle;
        }
        String generatedAtUtc = ISO_UTC.format(clock.instant().truncatedTo(ChronoUnit.SECONDS));
        return new DocView(title, generatedAtUtc, String.valueOf(rev), sections);
    }

    @Override
    public String renderIndexHtml(DocView view) {
        Objects.requireNonNull(view, "view must not be null");
        StringBuilder out = new StringBuilder(1024);
        out.append(HTML_DOCTYPE)
                .append("<html lang=\"").append(HTML_LANG).append("\">\n")
                .append("<head>\n")
                .append(HTML_META_UTF8)
                .append("<title>").append(SafeMarkdown.escapeHtml(view.title())).append("</title>\n")
                .append("<style>\n").append(CSS).append("</style>\n")
                .append("</head>\n")
                .append("<body>\n")
                .append("<header class=\"doc-header\"><h1>").append(SafeMarkdown.escapeHtml(view.title())).append("</h1>")
                .append("<p class=\"doc-meta\">").append(META_SOURCE_REV_PREFIX).append(SafeMarkdown.escapeHtml(view.sourceRev()))
                .append(META_GENERATED_PREFIX).append(SafeMarkdown.escapeHtml(view.generatedAtUtc())).append("</p></header>\n")
                .append("<nav class=\"doc-toc\"><h2>目录</h2>\n")
                .append("<ol class=\"doc-toc-list\">\n");
        for (DocSection section : view.sections()) {
            out.append("<li><a href=\"#").append(anchorId(section.objectId())).append("\">")
                    .append(SafeMarkdown.escapeHtml(section.title())).append("</a></li>\n");
        }
        out.append("</ol>\n</nav>\n<main class=\"doc-main\">\n");
        for (DocSection section : view.sections()) {
            out.append("<section class=\"doc-section\" id=\"").append(anchorId(section.objectId())).append("\">\n")
                    .append("<h2>").append(SafeMarkdown.escapeHtml(section.title()))
                    .append(" <span class=\"doc-short-id\">").append(SafeMarkdown.escapeHtml(shortId(section.objectId())))
                    .append("</span></h2>\n");
            if (!section.bodyHtml().isEmpty()) {
                out.append(section.bodyHtml());
            }
            out.append("</section>\n");
        }
        out.append("</main>\n</body>\n</html>\n");
        return out.toString();
    }

    /**
     * 目录锚点：{@link #ANCHOR_PREFIX} + 对象短 ID（id 前 8 位）。
     * 服务端写 doc.json / 自定义模板时可复用，保持与整页 HTML 一致。
     */
    public static String anchorId(String objectId) {
        Objects.requireNonNull(objectId, "objectId must not be null");
        return ANCHOR_PREFIX + shortId(objectId);
    }

    private static String shortId(String objectId) {
        return objectId.length() <= SHORT_ID_LENGTH ? objectId : objectId.substring(0, SHORT_ID_LENGTH);
    }

    private static String parentIdText(StoredObject object) {
        return object.parentId() == null ? null : object.parentId().value();
    }

    // ------------------------------------------------------------------
    // settings：DocView.title 与「环境」小节
    // ------------------------------------------------------------------

    private static String settingsTitle(StoredObject settings) {
        if (settings == null) {
            return null;
        }
        return payloadText(settings.payload().get(KEY_TITLE));
    }

    private static void appendEnvironmentSection(List<DocSection> sections, StoredObject settings) {
        JsonNode servers = settings.payload().get(KEY_SERVERS);
        if (servers == null || !servers.isArray() || servers.isEmpty()) {
            return;
        }
        StringBuilder body = new StringBuilder(SERVERS_LIST_HEAD);
        for (JsonNode server : servers) {
            String url = payloadText(server.get(KEY_SERVER_URL));
            if (url == null) {
                continue;
            }
            body.append("<li>").append(SafeMarkdown.escapeHtml(url));
            String description = payloadText(server.get(KEY_SERVER_DESCRIPTION));
            if (description != null) {
                body.append(FIELD_SEPARATOR).append(SafeMarkdown.escapeHtml(description));
            }
            body.append("</li>\n");
        }
        body.append(LIST_TAIL);
        sections.add(new DocSection(settings.id().value(), settings.kind().code(),
                parentIdText(settings), settings.orderKey(), ENVIRONMENT_SECTION_TITLE, body.toString()));
    }

    // ------------------------------------------------------------------
    // 标题取值优先级（docs/03 §4.1 渲染规则第 1 条）
    // ------------------------------------------------------------------

    private static String operationTitle(StoredObject object) {
        JsonNode summary = payloadChild(object, KEY_MANUAL, KEY_SUMMARY);
        String title = payloadText(summary);
        return title != null ? title : fallbackTitle(object);
    }

    private static String schemaTitle(StoredObject object) {
        String title = payloadText(object.payload().get(KEY_NAME));
        return title != null ? title : fallbackTitle(object);
    }

    private static String folderTitle(StoredObject object) {
        String title = payloadText(object.payload().get(KEY_NAME));
        return title != null ? title : fallbackTitle(object);
    }

    private static String documentTitle(StoredObject object) {
        String title = payloadText(object.payload().get(KEY_TITLE));
        return title != null ? title : fallbackTitle(object);
    }

    private static String fallbackTitle(StoredObject object) {
        return object.kind().code() + FALLBACK_TITLE_SEPARATOR + shortId(object.id().value());
    }

    // ------------------------------------------------------------------
    // operation body：端点代码块 → 参数表 → 响应列表 → manual.description → 认证占位
    // ------------------------------------------------------------------

    private static String operationBody(StoredObject object, SchemaFields fields) {
        StringBuilder body = new StringBuilder(256);
        appendEndpointBlock(body, object);
        appendParameterTable(body, object);
        JsonNode notes = object.payload().path(KEY_MANUAL).path("fieldDescriptions");
        fields.append(body, "请求体", payloadChild(object, KEY_CONTRACT, "requestBody"), notes);
        appendResponseList(body, object, fields, notes);
        appendManualDescription(body, object);
        appendAuthPlaceholder(body, object);
        return body.toString();
    }

    private static void appendEndpointBlock(StringBuilder body, StoredObject object) {
        JsonNode contract = object.payload().get(KEY_CONTRACT);
        if (contract == null || !contract.isObject()) {
            return;
        }
        String method = payloadText(contract.get(KEY_METHOD));
        String path = payloadText(contract.get(KEY_PATH));
        if (method == null || path == null) {
            return;
        }
        body.append(String.format(CODE_BLOCK_TEMPLATE, ENDPOINT_LANGUAGE_ATTR,
                SafeMarkdown.escapeHtml(method) + METHOD_PATH_SEPARATOR + SafeMarkdown.escapeHtml(path)));
    }

    private static void appendParameterTable(StringBuilder body, StoredObject object) {
        JsonNode parameters = payloadChild(object, KEY_CONTRACT, KEY_PARAMETERS);
        if (parameters == null || !parameters.isArray() || parameters.isEmpty()) {
            return;
        }
        JsonNode pathValues = payloadChild(object, KEY_EXECUTION, KEY_PATH_VALUES);
        StringBuilder rows = new StringBuilder();
        for (JsonNode parameter : parameters) {
            if (parameter == null || !parameter.isObject()) {
                continue;
            }
            String name = payloadText(parameter.get(KEY_PARAM_NAME));
            String in = payloadText(parameter.get(KEY_PARAM_IN));
            String type = payloadText(payloadChildNode(payloadChildNode(parameter, KEY_PARAM_SCHEMA), KEY_PARAM_TYPE));
            boolean required = parameter.path(KEY_PARAM_REQUIRED).asBoolean(false);
            rows.append("<tr><td>").append(SafeMarkdown.escapeHtml(orEmpty(in)))
                    .append("</td><td>").append(SafeMarkdown.escapeHtml(orEmpty(name)))
                    .append("</td><td>").append(SafeMarkdown.escapeHtml(orEmpty(type)))
                    .append("</td><td>").append(required ? REQUIRED_YES : REQUIRED_NO)
                    .append("</td><td>").append(SafeMarkdown.escapeHtml(parameterExample(parameter, name, pathValues)))
                    .append("</td></tr>\n");
        }
        if (rows.length() > 0) {
            body.append(H3_PARAMS).append(PARAM_TABLE_HEAD).append(rows).append(PARAM_TABLE_TAIL);
        }
    }

    /** 示例列取值：contract.parameters[].example 优先，缺省回落 execution.pathValues[name]。 */
    private static String parameterExample(JsonNode parameter, String name, JsonNode pathValues) {
        String in = parameter.path(KEY_PARAM_IN).asText("");
        if ("header".equalsIgnoreCase(in) || "cookie".equalsIgnoreCase(in)
                || name != null && name.matches("(?i).*(token|password|passwd|secret|credential|api[-_]?key|signature|密钥|密码).*")) {
            return EMPTY_CELL;
        }
        JsonNode example = parameter.get(KEY_PARAM_EXAMPLE);
        if (example != null && example.isValueNode()) {
            return example.asText("");
        }
        if (pathValues != null && pathValues.isObject() && name != null) {
            JsonNode value = pathValues.get(name);
            if (value != null && value.isValueNode()) {
                return value.asText("");
            }
        }
        return EMPTY_CELL;
    }

    private static void appendResponseList(StringBuilder body, StoredObject object, SchemaFields fields, JsonNode notes) {
        JsonNode responses = payloadChild(object, KEY_CONTRACT, KEY_RESPONSES);
        if (responses == null || !responses.isObject() || responses.isEmpty()) {
            return;
        }
        List<String> statuses = new ArrayList<>();
        responses.fieldNames().forEachRemaining(statuses::add);
        // 状态码纯数字按数值升序，其余（如 default）排在数字之后按字典序（docs/03 §4.1 确定性要求）
        statuses.sort((a, b) -> {
            Long numericA = parseNumericStatus(a);
            Long numericB = parseNumericStatus(b);
            if (numericA != null && numericB != null) {
                return Long.compare(numericA, numericB);
            }
            if (numericA != null) {
                return -1;
            }
            if (numericB != null) {
                return 1;
            }
            return a.compareTo(b);
        });
        StringBuilder items = new StringBuilder();
        for (String status : statuses) {
            JsonNode response = responses.get(status);
            String contentTypes = sortedContentTypes(response);
            String description = payloadText(response == null ? null : response.get(KEY_DESCRIPTION));
            String item = joinNonEmpty(FIELD_SEPARATOR, status, contentTypes, description);
            if (item.isEmpty()) {
                continue;
            }
            items.append("<li>").append(SafeMarkdown.escapeHtml(item)).append("</li>\n");
        }
        if (items.length() > 0) {
            body.append(H3_RESPONSES).append(RESPONSES_LIST_HEAD).append(items).append(LIST_TAIL);
        }
        for (String status : statuses) {
            fields.append(body, "响应 " + status, responses.get(status), notes);
        }
    }

    /** content 类型键排序后以「、」连接，保证字段序不影响输出。 */
    private static String sortedContentTypes(JsonNode response) {
        JsonNode content = response == null ? null : response.get(KEY_RESPONSE_CONTENT);
        if (content == null || !content.isObject() || content.isEmpty()) {
            return EMPTY_CELL;
        }
        List<String> types = new ArrayList<>();
        content.fieldNames().forEachRemaining(types::add);
        types.sort(String::compareTo);
        return String.join(CONTENT_TYPE_SEPARATOR, types);
    }

    private static void appendManualDescription(StringBuilder body, StoredObject object) {
        String description = payloadText(payloadChild(object, KEY_MANUAL, KEY_DESCRIPTION));
        if (description == null) {
            return;
        }
        body.append(SafeMarkdown.render(description));
    }

    /** 认证方式：authRef 一律显示占位文本，绝不回显引用名或密钥形态（docs/03 §4.1 去密要求）。 */
    private static void appendAuthPlaceholder(StringBuilder body, StoredObject object) {
        String authRef = payloadText(payloadChild(object, KEY_EXECUTION, KEY_AUTH_REF));
        if (authRef == null) {
            return;
        }
        body.append(H3_AUTH).append("<p>").append(AUTH_REF_PLACEHOLDER).append("</p>\n");
    }

    // ------------------------------------------------------------------
    // schema / document body
    // ------------------------------------------------------------------

    private static String schemaBody(StoredObject object) {
        JsonNode schema = object.payload().get(KEY_SCHEMA);
        if (schema == null || schema.isValueNode() || schema.isNull()) {
            return EMPTY_CELL;
        }
        return String.format(CODE_BLOCK_TEMPLATE,
                String.format(LANGUAGE_ATTR_TEMPLATE, LANGUAGE_JSON), SafeMarkdown.escapeHtml(canonicalText(schema)));
    }

    /** CanonicalJson 规范化文本（docs/03 §4.1）；含超精度数值等非法输入时回落 Jackson 文本，不抛异常。 */
    private static String canonicalText(JsonNode node) {
        try {
            return CanonicalJson.canonicalizeToString(node);
        } catch (IllegalArgumentException e) {
            return node.toString();
        }
    }

    private static String documentBody(StoredObject object) {
        String markdown = payloadText(object.payload().get(KEY_BODY));
        if (markdown == null) {
            markdown = payloadText(object.payload().get(KEY_BODY_ALIAS_MARKDOWN));
        }
        if (markdown == null) {
            markdown = payloadText(object.payload().get(KEY_BODY_ALIAS_DESCRIPTION));
        }
        return markdown == null ? EMPTY_CELL : SafeMarkdown.render(markdown);
    }

    // ------------------------------------------------------------------
    // JSON 读取小工具
    // ------------------------------------------------------------------

    private static JsonNode payloadChild(StoredObject object, String sectionKey, String childKey) {
        return payloadChildNode(object.payload().get(sectionKey), childKey);
    }

    private static JsonNode payloadChildNode(JsonNode section, String childKey) {
        return section == null || !section.isObject() ? null : section.get(childKey);
    }

    /** 读取文本值节点；缺失、非文本或空白一律按 null 处理（渲染降级，不抛异常）。 */
    private static String payloadText(JsonNode node) {
        if (node == null || !node.isTextual()) {
            return null;
        }
        String value = node.textValue();
        return value == null || value.isBlank() ? null : value;
    }

    private static String orEmpty(String value) {
        return value == null ? EMPTY_CELL : value;
    }

    /** 纯数字键解析为数值；空串、含非数字或超出 long 范围时返回 null（降级按字典序，不抛异常）。 */
    private static Long parseNumericStatus(String value) {
        if (value.isEmpty() || value.length() > 18) {
            return null;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) {
                return null;
            }
        }
        return Long.parseLong(value);
    }

    private static String joinNonEmpty(String separator, String... parts) {
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (part == null || part.isEmpty()) {
                continue;
            }
            if (out.length() > 0) {
                out.append(separator);
            }
            out.append(part);
        }
        return out.toString();
    }
}
