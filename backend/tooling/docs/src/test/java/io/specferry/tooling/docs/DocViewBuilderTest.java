package io.specferry.tooling.docs;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.revision.StoredObject;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DocViewBuilder 契约测试（docs/03 §4.1 渲染规则第 1–7 条 + §4.2 发布验收）：
 * 排序与标题优先级、四类 section 的 bodyHtml、注入防护与密钥占位、整页 HTML 结构、
 * 固定 Clock 下的确定性、空集与大 payload 边界。
 */
class DocViewBuilderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 渲染时刻固定为 2026-01-15T08:30:00Z，保证 generatedAtUtc 确定。 */
    private static final String FIXED_TIME_UTC = "2026-01-15T08:30:00Z";

    // 固定 UUID（v4 规范小写），前 8 位互不相同，断言可直接引用
    private static final String ID_SETTINGS = "dddddddd-0000-4000-b000-000000000005";
    private static final String ID_FOLDER_ROOT = "11111111-0000-4000-8000-000000000001";
    private static final String ID_FOLDER_CHILD = "22222222-0000-4000-8000-000000000002";
    private static final String ID_OPERATION = "114c65a9-e826-4240-be44-10a729b04e17";
    private static final String ID_SCHEMA = "bbbbbbbb-0000-4000-9000-000000000003";
    private static final String ID_DOCUMENT = "cccccccc-0000-4000-a000-000000000004";

    private static final int SOURCE_REV = 42;
    private static final int ONE_MB = 1_000_000;

    // ------------------------------------------------------------------
    // 目录与排序、标题优先级
    // ------------------------------------------------------------------

    @Nested
    class Sections {

        @Test
        void buildsSectionsInOrderKeyOrderRegardlessOfInputOrder() {
            DocView view = renderSample();

            // 样例故意乱序传入；期望按 orderKey 升序：0000(settings) → 0100/0110(folder) → a100/a200/a300
            assertThat(view.sections()).extracting(DocSection::objectId).containsExactly(
                    ID_SETTINGS, ID_FOLDER_ROOT, ID_FOLDER_CHILD, ID_OPERATION, ID_SCHEMA, ID_DOCUMENT);
            assertThat(view.sections()).extracting(DocSection::orderKey)
                    .containsExactly("0000", "0100", "0110", "a100", "a200", "a300");
            assertThat(view.sections()).extracting(DocSection::kind)
                    .containsExactly("settings", "folder", "folder", "operation", "schema", "document");
        }

        @Test
        void resolvesTitleByKindPriority() {
            DocView view = renderSample();

            // settings→「环境」小节；folder→name；operation→manual.summary；schema→name；document→payload.title
            assertThat(view.sections()).extracting(DocSection::title).containsExactly(
                    "环境", "订单管理", "订单查询", "查询订单", "Order", "使用指南");
        }

        @Test
        void sameOrderKeyTiesBreakById() {
            // 两个 operation 同 orderKey，按 id 字典序；输入顺序故意倒置
            List<StoredObject> objects = List.of(
                    operation(ObjectKind.OPERATION, "eeeeeeee-0000-4000-8000-000000000007", null, "b000", "后者"),
                    operation(ObjectKind.OPERATION, "eeeeeeee-0000-4000-8000-000000000006", null, "b000", "前者"));

            DocView view = renderer().render(objects, SOURCE_REV, "站点");

            assertThat(view.sections()).extracting(DocSection::objectId).containsExactly(
                    "eeeeeeee-0000-4000-8000-000000000006", "eeeeeeee-0000-4000-8000-000000000007");
        }

        @Test
        void deepFolderChainSortedCorrectly() {
            String folderTop = "aaaaaaaa-0000-4000-8000-000000000011";
            String folderMid = "aaaaaaaa-0000-4000-8000-000000000012";
            String folderLeaf = "aaaaaaaa-0000-4000-8000-000000000013";
            List<StoredObject> objects = List.of(
                    operation(ObjectKind.OPERATION, ID_OPERATION, ObjectId.of(folderLeaf), "0121", "叶子下接口"),
                    folder(folderLeaf, ObjectId.of(folderMid), "0120"),
                    folder(folderMid, ObjectId.of(folderTop), "0110"),
                    folder(folderTop, null, "0100"));

            DocView view = renderer().render(objects, SOURCE_REV, "站点");

            assertThat(view.sections()).extracting(DocSection::objectId).containsExactly(
                    folderTop, folderMid, folderLeaf, ID_OPERATION);
            // parentId 链条正确透传，根目录为 null
            assertThat(view.sections()).extracting(DocSection::parentId).containsExactly(
                    null, folderTop, folderMid, folderLeaf);
        }

        @Test
        void unknownKindsProduceNoSection() {
            List<StoredObject> objects = List.of(
                    new StoredObject(ObjectId.of("eeeeeeee-0000-4000-8000-000000000021"), ObjectKind.ENVIRONMENT,
                            null, "0100", MAPPER.createObjectNode().put("name", "开发环境")),
                    new StoredObject(ObjectId.of("eeeeeeee-0000-4000-8000-000000000022"), ObjectKind.EXAMPLE,
                            null, "0200", MAPPER.createObjectNode().put("name", "示例")),
                    // settings 无 servers 时也不产生「环境」小节
                    settings(ID_SETTINGS, "0000", null));

            DocView view = renderer().render(objects, SOURCE_REV, "站点");

            assertThat(view.sections()).isEmpty();
        }
    }

    // ------------------------------------------------------------------
    // operation body
    // ------------------------------------------------------------------

    @Nested
    class OperationBody {

        @Test
        void rendersRequestAndResponseFromThisRevisionWithoutExamplesOrRecursiveExpansion() throws Exception {
            var operation = new StoredObject(ObjectId.of(ID_OPERATION), ObjectKind.OPERATION, null, "a",
                    (ObjectNode) MAPPER.readTree("""
                    {"contract":{"method":"POST","path":"/orders",
                      "requestBody":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/Order"}}}},
                      "responses":{"201":{"content":{"application/json":{"schema":{"type":"array","items":{
                        "type":"object","properties":{"createdId":{"type":"string","description":"<created>"}}
                      }}}}},"400":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/Missing"}}}}}
                    },"execution":{"body":"private-value"}}
                    """));
            var schema = new StoredObject(ObjectId.of(ID_SCHEMA), ObjectKind.SCHEMA, null, "b",
                    (ObjectNode) MAPPER.readTree("""
                    {"name":"Order","schema":{"type":"object","required":["sku"],"properties":{
                      "sku":{"type":"string","example":"private-value"},
                      "children":{"type":"array","items":{"$ref":"#/components/schemas/Order"}}}}}
                    """));
            String body = sectionOf(renderer().render(List.of(operation, schema), 3, "成员站"), ID_OPERATION).bodyHtml();
            assertThat(body).contains("请求体", "application/json", "Order", "sku", "必填", "响应 201",
                            "createdId", "&lt;created&gt;", "Missing", "未解析")
                    .doesNotContain("private-value", "<created>").hasSizeLessThan(5000);
        }

        @Test
        void followsRenderingRuleOrder() {
            String body = sectionOf(renderSample(), ID_OPERATION).bodyHtml();

            // 规则第 2 条顺序：端点代码块 → 参数表 → 响应列表 → manual.description → 认证方式
            int endpoint = body.indexOf("language-http");
            int params = body.indexOf("<h3>参数</h3>");
            int responses = body.indexOf("<h3>响应</h3>");
            int description = body.indexOf("只允许本人查询");
            int auth = body.indexOf("<h3>认证方式</h3>");
            assertThat(endpoint).isGreaterThan(0).isLessThan(params);
            assertThat(params).isLessThan(responses);
            assertThat(responses).isLessThan(description);
            assertThat(description).isLessThan(auth);
        }

        @Test
        void rendersEndpointParamsAndResponses() {
            String body = sectionOf(renderSample(), ID_OPERATION).bodyHtml();

            assertThat(body).contains("<pre><code class=\"language-http\">GET /orders/{id}</code></pre>");
            // 参数表：位置/名称/类型/必填/示例；示例优先 param.example，缺省回落 execution.pathValues
            assertThat(body).contains("<tr><td>path</td><td>id</td><td>string</td><td>是</td><td>1001</td></tr>");
            assertThat(body).contains("<tr><td>query</td><td>status</td><td>integer</td><td>否</td><td>CREATED</td></tr>");
            // 响应列表：状态码 · content 类型 · 描述；无 content 时只有状态码与描述
            assertThat(body).contains("<li>200 · application/json · 订单详情</li>");
            assertThat(body).contains("<li>404 · 订单不存在</li>");
        }

        @Test
        void rendersManualDescriptionMarkdownSubset() {
            String body = sectionOf(renderSample(), ID_OPERATION).bodyHtml();

            assertThat(body).contains("<p>只允许本人查询。</p>");
            assertThat(body).contains("<pre><code class=\"language-bash\">curl -H &quot;Accept: application/json&quot; /orders/1001</code></pre>");
        }

        @Test
        void neverLeaksExtensionsProvenanceOrExecutionDetails() {
            String body = sectionOf(renderSample(), ID_OPERATION).bodyHtml();

            assertThat(body)
                    .doesNotContain("x-internal-note")
                    .doesNotContain("内部备注")
                    .doesNotContain("order-service")
                    .doesNotContain("{{baseUrl}}")
                    .doesNotContain("timeoutMs")
                    .doesNotContain("15000");
        }

        @Test
        void htmlInjectionInDescriptionEscapedAsText() {
            String body = operationBodyWithDescription("正文 <script>alert(1)</script> 与 <img src=x onerror=alert(1)> 结尾");

            assertThat(body).contains("&lt;script&gt;alert(1)&lt;/script&gt;");
            assertThat(body).contains("&lt;img src=x onerror=alert(1)&gt;");
            assertThat(body).doesNotContain("<script>");
            assertThat(body).doesNotContain("<img");
        }

        @Test
        void linkInjectionControlledByProtocolWhitelist() {
            String body = operationBodyWithDescription(
                    "看 [文档](https://example.com/a) 与 [点我](javascript:alert(1))");

            assertThat(body).contains("<a href=\"https://example.com/a\" rel=\"noopener noreferrer\">文档</a>");
            assertThat(body).doesNotContain("<a href=\"javascript:");
            assertThat(body).contains("[点我](javascript:alert(1))");
        }

        @Test
        void authRefShownAsPlaceholderOnly() {
            String body = sectionOf(renderSample(), ID_OPERATION).bodyHtml();

            assertThat(body).contains(DocViewBuilder.AUTH_REF_PLACEHOLDER);
            // 绝不出现引用名或任何明文密钥形态
            assertThat(body)
                    .doesNotContain("order-read")
                    .doesNotContain("secret:")
                    .doesNotContain("Bearer ")
                    .doesNotContain("sk-");
        }
    }

    // ------------------------------------------------------------------
    // schema / document / folder / settings
    // ------------------------------------------------------------------

    @Nested
    class OtherKinds {

        @Test
        void schemaBodyRendersCanonicalJsonEscaped() {
            String body = sectionOf(renderSample(), ID_SCHEMA).bodyHtml();

            assertThat(body).contains("<pre><code class=\"language-json\">");
            // CanonicalJson 规范化：键按序；正文全量转义（含引号与 <）
            assertThat(body).contains("{&quot;description&quot;:&quot;id &lt; 1001 的订单&quot;,"
                    + "&quot;properties&quot;:{&quot;id&quot;:{&quot;type&quot;:&quot;string&quot;}},"
                    + "&quot;type&quot;:&quot;object&quot;}");
        }

        @Test
        void documentBodyRendersMarkdownWithTitle() {
            DocSection document = sectionOf(renderSample(), ID_DOCUMENT);

            assertThat(document.title()).isEqualTo("使用指南");
            assertThat(document.bodyHtml())
                    .contains("<h2>前置条件</h2>")
                    .contains("<p>已完成实名认证。</p>")
                    .contains("<li>步骤一</li>");
        }

        @Test
        void folderBodyEmptyAndSettingsYieldEnvironmentSection() {
            DocView view = renderSample();

            assertThat(sectionOf(view, ID_FOLDER_ROOT).bodyHtml()).isEmpty();
            assertThat(sectionOf(view, ID_FOLDER_CHILD).bodyHtml()).isEmpty();

            DocSection environment = sectionOf(view, ID_SETTINGS);
            assertThat(environment.title()).isEqualTo(DocViewBuilder.ENVIRONMENT_SECTION_TITLE);
            assertThat(environment.kind()).isEqualTo("settings");
            assertThat(environment.bodyHtml()).contains("<li>https://api.example.com · 生产环境</li>");
        }

        @Test
        void settingsTitleDrivesViewTitle() {
            assertThat(renderSample().title()).isEqualTo("契舟示例站点");
            // 无 settings 时回落 siteTitle
            assertThat(renderer().render(List.of(folder(ID_FOLDER_ROOT, null, "0100")), SOURCE_REV, "站点标题缺省").title())
                    .isEqualTo("站点标题缺省");
        }
    }

    // ------------------------------------------------------------------
    // 整页 HTML、确定性、边界
    // ------------------------------------------------------------------

    @Nested
    class IndexHtml {

        @Test
        void rendersDoctypeTocAndSectionsInOrder() {
            DocView view = renderSample();
            String html = renderer().renderIndexHtml(view);

            assertThat(html).startsWith("<!DOCTYPE html>");
            assertThat(html).contains("<title>契舟示例站点</title>");
            // 目录含全部 title 与锚点
            assertThat(html).contains("<a href=\"#sec-114c65a9\">查询订单</a>");
            assertThat(html).contains("<a href=\"#sec-11111111\">订单管理</a>");
            assertThat(html).contains("<a href=\"#sec-bbbbbbbb\">Order</a>");
            assertThat(html).contains("<a href=\"#sec-dddddddd\">环境</a>");
            // 节标题锚点附短 ID（id 前 8 位）
            assertThat(html).contains("id=\"sec-114c65a9\"");
            assertThat(html).contains("<span class=\"doc-short-id\">114c65a9</span>");
            // section 顺序与 sections 一致
            int settingsIndex = html.indexOf("id=\"sec-dddddddd\"");
            int rootIndex = html.indexOf("id=\"sec-11111111\"");
            int childIndex = html.indexOf("id=\"sec-22222222\"");
            int operationIndex = html.indexOf("id=\"sec-114c65a9\"");
            int schemaIndex = html.indexOf("id=\"sec-bbbbbbbb\"");
            int documentIndex = html.indexOf("id=\"sec-cccccccc\"");
            assertThat(settingsIndex).isLessThan(rootIndex);
            assertThat(rootIndex).isLessThan(childIndex);
            assertThat(childIndex).isLessThan(operationIndex);
            assertThat(operationIndex).isLessThan(schemaIndex);
            assertThat(schemaIndex).isLessThan(documentIndex);
            // 正文转义一致性：bodyHtml 原样嵌入
            assertThat(html).contains(sectionOf(view, ID_OPERATION).bodyHtml().stripTrailing());
        }

        @Test
        void renderingIsDeterministicWithFixedClock() {
            DocView first = renderSample();
            DocView second = renderSample();

            assertThat(first.generatedAtUtc()).isEqualTo(FIXED_TIME_UTC);
            assertThat(first).isEqualTo(second);
            assertThat(renderer().renderIndexHtml(first)).isEqualTo(renderer().renderIndexHtml(second));
        }

        @Test
        void emptyObjectSetYieldsEmptySectionsAndRenderableIndex() {
            DocView view = renderer().render(List.of(), SOURCE_REV, "空站点");

            assertThat(view.sections()).isEmpty();
            assertThat(view.sourceRev()).isEqualTo(String.valueOf(SOURCE_REV));
            String html = renderer().renderIndexHtml(view);
            assertThat(html).startsWith("<!DOCTYPE html>");
            assertThat(html).contains("目录");
            assertThat(html).doesNotContain("<section");
        }

        @Test
        void oneMegabyteSchemaRendersWithoutOom() {
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("name", "Big");
            payload.putObject("schema").put("description", "x".repeat(ONE_MB));

            DocView view = renderer().render(
                    List.of(new StoredObject(ObjectId.of(ID_SCHEMA), ObjectKind.SCHEMA, null, "0100", payload)),
                    SOURCE_REV, "站点");

            assertThat(view.sections()).hasSize(1);
            assertThat(view.sections().get(0).bodyHtml().length()).isGreaterThan(ONE_MB);
        }
    }

    // ------------------------------------------------------------------
    // 契约与入参校验
    // ------------------------------------------------------------------

    @Nested
    class Contract {

        @Test
        void recordsValidateAndFreezeStateAndRendererRejectsNullArguments() {
            assertThatThrownBy(() -> new DocSection(null, "operation", null, "a", "t", ""))
                    .isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> new DocView(null, FIXED_TIME_UTC, "1", List.of()))
                    .isInstanceOf(NullPointerException.class);

            DocView view = new DocView("t", FIXED_TIME_UTC, "1", new ArrayList<>());
            assertThatThrownBy(() -> view.sections().add(new DocSection("x", "folder", null, "a", "t", "")))
                    .isInstanceOf(UnsupportedOperationException.class);

            DocViewBuilder builder = renderer();
            assertThatThrownBy(() -> builder.render(null, SOURCE_REV, "站点")).isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> builder.render(List.of(new StoredObject(
                            ObjectId.of(ID_OPERATION), ObjectKind.OPERATION, null, "a", null)), SOURCE_REV, "站点"))
                    .isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> builder.renderIndexHtml(null)).isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> new DocViewBuilder(null)).isInstanceOf(NullPointerException.class);
        }
    }

    // ------------------------------------------------------------------
    // 样例构建（payload 语义参照 contract/samples/operation-get-order.yaml 的扁平 payload）
    // ------------------------------------------------------------------

    private static DocViewBuilder renderer() {
        return new DocViewBuilder(Clock.fixed(Instant.parse(FIXED_TIME_UTC), ZoneOffset.UTC));
    }

    private static DocView renderSample() {
        return renderer().render(sampleObjects(), SOURCE_REV, "缺省标题");
    }

    private static DocSection sectionOf(DocView view, String objectId) {
        return view.sections().stream()
                .filter(section -> section.objectId().equals(objectId))
                .findFirst()
                .orElseThrow(() -> new AssertionError("缺少 section: " + objectId));
    }

    /** 完整样例集：settings、两层 folder、operation、schema、document；构造顺序故意乱序。 */
    static List<StoredObject> sampleObjects() {
        List<StoredObject> objects = new ArrayList<>();
        objects.add(operation(ObjectKind.OPERATION, ID_OPERATION, ObjectId.of(ID_FOLDER_CHILD), "a100", "查询订单"));
        objects.add(folder(ID_FOLDER_CHILD, ObjectId.of(ID_FOLDER_ROOT), "0110"));
        objects.add(new StoredObject(ObjectId.of(ID_SCHEMA), ObjectKind.SCHEMA, ObjectId.of(ID_FOLDER_CHILD),
                "a200", schemaPayload()));
        objects.add(folder(ID_FOLDER_ROOT, null, "0100"));
        objects.add(new StoredObject(ObjectId.of(ID_DOCUMENT), ObjectKind.DOCUMENT, ObjectId.of(ID_FOLDER_ROOT),
                "a300", documentPayload()));
        objects.add(settings(ID_SETTINGS, "0000", serversPayload()));
        return objects;
    }

    private static StoredObject folder(String id, ObjectId parentId, String orderKey) {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("name", id.equals(ID_FOLDER_ROOT) ? "订单管理" : "订单查询");
        return new StoredObject(ObjectId.of(id), ObjectKind.FOLDER, parentId, orderKey, payload);
    }

    private static StoredObject settings(String id, String orderKey, ArrayNode servers) {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("title", "契舟示例站点");
        if (servers != null) {
            payload.set("servers", servers);
        }
        return new StoredObject(ObjectId.of(id), ObjectKind.SETTINGS, null, orderKey, payload);
    }

    private static ArrayNode serversPayload() {
        ArrayNode servers = MAPPER.createArrayNode();
        ObjectNode production = servers.addObject();
        production.put("url", "https://api.example.com");
        production.put("description", "生产环境");
        return servers;
    }

    private static StoredObject operation(ObjectKind kind, String id, ObjectId parentId, String orderKey, String summary) {
        ObjectNode payload = MAPPER.createObjectNode();
        ObjectNode contract = payload.putObject("contract");
        contract.put("method", "GET");
        contract.put("path", "/orders/{id}");
        ArrayNode parameters = contract.putArray("parameters");
        ObjectNode idParam = parameters.addObject();
        idParam.put("in", "path");
        idParam.put("name", "id");
        idParam.put("required", true);
        idParam.putObject("schema").put("type", "string");
        ObjectNode statusParam = parameters.addObject();
        statusParam.put("in", "query");
        statusParam.put("name", "status");
        statusParam.put("required", false);
        statusParam.putObject("schema").put("type", "integer");
        statusParam.put("example", "CREATED");
        ObjectNode responses = contract.putObject("responses");
        ObjectNode ok = responses.putObject("200");
        ok.put("description", "订单详情");
        ok.putObject("content").putObject("application/json").putObject("schema").put("type", "object");
        responses.putObject("404").put("description", "订单不存在");

        ObjectNode manual = payload.putObject("manual");
        manual.put("summary", summary);
        manual.put("description", "只允许本人查询。\n\n```bash\ncurl -H \"Accept: application/json\" /orders/1001\n```");

        ObjectNode execution = payload.putObject("execution");
        execution.put("authRef", "secret:order-read");
        execution.put("baseUrl", "{{baseUrl}}");
        execution.put("timeoutMs", 15000);
        execution.putObject("pathValues").put("id", "1001");

        payload.putObject("provenance").put("source", "spring").put("key", "order-service:findOrder");
        payload.putObject("extensions").put("x-internal-note", "<内部备注>");
        return new StoredObject(ObjectId.of(id), kind, parentId, orderKey, payload);
    }

    /** 注入防护用单 operation：manual.description 换成指定文本。 */
    private static String operationBodyWithDescription(String description) {
        StoredObject object = operation(ObjectKind.OPERATION, ID_OPERATION, null, "a100", "查询订单");
        ((ObjectNode) object.payload().get("manual")).put("description", description);
        return sectionOf(renderer().render(List.of(object), SOURCE_REV, "站点"), ID_OPERATION).bodyHtml();
    }

    private static ObjectNode schemaPayload() {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("name", "Order");
        payload.put("dialect", "json-schema-2020-12");
        ObjectNode schema = payload.putObject("schema");
        schema.put("type", "object");
        schema.put("description", "id < 1001 的订单");
        schema.putObject("properties").putObject("id").put("type", "string");
        return payload;
    }

    private static ObjectNode documentPayload() {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("title", "使用指南");
        payload.put("body", "## 前置条件\n\n已完成实名认证。\n\n- 步骤一\n- 步骤二");
        return payload;
    }
}
