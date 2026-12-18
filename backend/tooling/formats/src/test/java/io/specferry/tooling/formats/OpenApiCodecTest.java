package io.specferry.tooling.formats;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.CanonicalJson;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * OpenAPI 双向转换的 P0 契约测试：双形态等价、round-trip 语义保持、损失清单、边界与确定性。
 *
 * <p>round-trip 语义等价的已知差异（非契约字段，docs/03 §3 只要求可表达字段等价）：
 * operationId、operation 级 security/servers/callbacks、pathItem 级 summary/description
 * 在导入时按损失清单丢弃；info.version 会原样保存与还原。
 */
class OpenApiCodecTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Nested
    class Probe {

        @Test
        void detectsOpenapiFieldAsHighConfidenceInBothForms() {
            byte[] json = fixture("get-order.json");
            byte[] yaml = fixture("get-order.yaml");

            OpenApiCodec.ProbeResult jsonProbe = OpenApiCodec.probe(json);
            OpenApiCodec.ProbeResult yamlProbe = OpenApiCodec.probe(yaml);

            assertThat(jsonProbe.isDecodable()).isTrue();
            assertThat(jsonProbe.formatId()).isEqualTo("openapi");
            assertThat(jsonProbe.confidence()).isEqualTo(OpenApiCodec.CONFIDENCE_HIGH);
            assertThat(jsonProbe.detail()).contains("3.0.3");
            assertThat(yamlProbe.confidence()).isEqualTo(OpenApiCodec.CONFIDENCE_HIGH);
            assertThat(yamlProbe.detail()).contains("3.0.3");
        }

        @Test
        void reportsNoneForNonOpenapiContent() {
            assertThat(OpenApiCodec.probe(bytes("{\"swagger\": \"2.0\"}")).confidence())
                    .isEqualTo(OpenApiCodec.CONFIDENCE_NONE);
            assertThat(OpenApiCodec.probe(bytes("hello: world")).formatId())
                    .isEqualTo("unknown");
            assertThat(OpenApiCodec.probe(bytes("[]")).confidence())
                    .isEqualTo(OpenApiCodec.CONFIDENCE_NONE);
        }

        @Test
        void neverThrowsForUnparseableInput() {
            assertThat(OpenApiCodec.probe(null).confidence()).isEqualTo(OpenApiCodec.CONFIDENCE_NONE);
            assertThat(OpenApiCodec.probe(new byte[0]).confidence()).isEqualTo(OpenApiCodec.CONFIDENCE_NONE);
            assertThat(OpenApiCodec.probe("paths: [unclosed".getBytes(StandardCharsets.UTF_8)).confidence())
                    .isEqualTo(OpenApiCodec.CONFIDENCE_NONE);
        }

        @Test
        void rejectsExcessivelyNestedJsonDocument() {
            int depth = OpenApiCodec.MAX_NESTING_DEPTH + 16;
            String deep = "{\"openapi\":\"3.0.3\",\"x\":" + "[".repeat(depth) + "0" + "]".repeat(depth) + "}";
            assertThat(OpenApiCodec.probe(bytes(deep)).confidence()).isEqualTo(OpenApiCodec.CONFIDENCE_NONE);
            assertThatThrownBy(() -> OpenApiCodec.decode(bytes(deep)))
                    .isInstanceOf(OpenApiParseException.class);
        }
    }

    @Nested
    class Import {

        @Test
        void jsonAndYamlFormsProduceEqualObjectSets() {
            OpenApiImport fromJson = OpenApiCodec.decode(fixture("get-order.json"));
            OpenApiImport fromYaml = OpenApiCodec.decode(fixture("get-order.yaml"));

            assertThat(normalizedSignatures(fromJson))
                    .containsExactlyElementsOf(normalizedSignatures(fromYaml));
            assertThat(lossSignatures(fromJson))
                    .containsExactlyElementsOf(lossSignatures(fromYaml));
            assertThat(fromJson.operationCount()).isEqualTo(1);
            assertThat(fromJson.folderCount()).isEqualTo(1);
            assertThat(fromJson.schemaCount()).isEqualTo(1);
            assertThat(fromJson.hasSettings()).isTrue();
            // fixture 只丢 operationId，损失清单可精确匹配
            assertThat(lossSignatures(fromJson)).containsExactly("warning|/paths/~1orders~1{id}/get|OPERATION_FIELDS_DROPPED");
        }

        @Test
        void settingsCapturesTitleVersionAndGlobalSections() throws IOException {
            OpenApiImport result = OpenApiCodec.decode(fixture("get-order.json"));
            JsonNode original = MAPPER.readTree(fixture("get-order.json"));

            IrObject settings = result.objects().get(0);
            assertThat(settings.kind()).isEqualTo(ObjectKind.SETTINGS);
            assertThat(settings.orderKey()).isEqualTo("0000");
            assertThat(settings.isRoot()).isTrue();
            ObjectNodeAssert.on(settings.payload())
                    .hasText("title", "订单服务")
                    .hasText("openapiVersion", "3.0.3")
                    .hasText("version", "1.0.0");
            assertThat(canonical(settings.payload().get("servers")))
                    .isEqualTo(canonical(original.get("servers")));
            assertThat(canonical(settings.payload().get("security")))
                    .isEqualTo(canonical(original.get("security")));
            assertThat(canonical(settings.payload().get("tags")))
                    .isEqualTo(canonical(original.get("tags")));
            assertThat(canonical(settings.payload().get("securitySchemes")))
                    .isEqualTo(canonical(original.at("/components/securitySchemes")));
            assertThat(settings.payload().has("extensions")).isFalse();
        }

        @Test
        void operationPayloadCarriesContractManualAndProvenance() {
            OpenApiImport result = OpenApiCodec.decode(fixture("get-order.json"));

            IrObject operation = single(result, ObjectKind.OPERATION);
            assertThat(operation.kind()).isEqualTo(ObjectKind.OPERATION);
            assertThat(operation.orderKey()).isEqualTo("0002");
            ObjectNodeAssert.on(operation.payload()).hasText("protocol", "http");
            JsonNode contract = operation.payload().get("contract");
            assertThat(contract.get("method").asText()).isEqualTo("GET");
            assertThat(contract.get("path").asText()).isEqualTo("/orders/{id}");
            assertThat(contract.get("parameters").get(0).get("name").asText()).isEqualTo("id");
            assertThat(contract.has("requestBody")).isFalse();
            assertThat(contract.at("/responses/200/description").asText()).isEqualTo("订单详情");
            assertThat(operation.payload().get("manual").get("summary").asText()).isEqualTo("查询订单");
            assertThat(operation.payload().get("manual").get("description").asText())
                    .isEqualTo("只允许本人查询。需要订单读取权限。");
            ObjectNodeAssert.on(operation.payload().get("provenance"))
                    .hasText("source", "openapi")
                    .hasText("key", "GET /orders/{id}");
        }

        @Test
        void firstTagBecomesFolderAndOperationParent() {
            OpenApiImport result = OpenApiCodec.decode(fixture("get-order.json"));

            IrObject folder = single(result, ObjectKind.FOLDER);
            IrObject operation = single(result, ObjectKind.OPERATION);
            assertThat(folder.orderKey()).isEqualTo("0001");
            assertThat(folder.isRoot()).isTrue();
            assertThat(folder.payload().get("name").asText()).isEqualTo("orders");
            assertThat(operation.parentId()).isEqualTo(folder.id());
        }

        @Test
        void untaggedOperationHasNullParent() {
            OpenApiImport result = decodeYaml("""
                    openapi: "3.0.3"
                    info:
                      title: 无标签
                      version: "1.0.0"
                    paths:
                      /ping:
                        get:
                          responses:
                            "200": {description: ok}
                    """);

            assertThat(result.folderCount()).isZero();
            assertThat(single(result, ObjectKind.OPERATION).parentId()).isNull();
        }

        @Test
        void schemasImportVerbatimInNameOrder() {
            OpenApiImport result = decodeYaml("""
                    openapi: "3.0.3"
                    info:
                      title: 模型排序
                      version: "1.0.0"
                    components:
                      schemas:
                        Zeta:
                          type: string
                        Alpha:
                          type: object
                          properties:
                            size: {type: integer}
                    paths: {}
                    """);

            List<IrObject> schemas = result.objects().stream()
                    .filter(object -> object.kind() == ObjectKind.SCHEMA)
                    .toList();
            assertThat(schemas).hasSize(2);
            assertThat(schemas.get(0).payload().get("name").asText()).isEqualTo("Alpha");
            assertThat(schemas.get(0).orderKey()).isEqualTo("0001");
            assertThat(schemas.get(1).payload().get("name").asText()).isEqualTo("Zeta");
            assertThat(schemas.get(1).orderKey()).isEqualTo("0002");
            assertThat(canonical(schemas.get(1).payload().get("schema"))).isEqualTo("{\"type\":\"string\"}");
        }

        @Test
        void orderKeysAreStableAcrossRunsAndMethodsSplitByDictionaryOrder() {
            OpenApiImport first = OpenApiCodec.decode(fixture("get-order.json"));
            OpenApiImport second = OpenApiCodec.decode(fixture("get-order.json"));

            List<String> firstKeys = first.objects().stream()
                    .map(object -> object.kind().code() + ":" + object.orderKey()).toList();
            List<String> secondKeys = second.objects().stream()
                    .map(object -> object.kind().code() + ":" + object.orderKey()).toList();
            assertThat(firstKeys).containsExactly("settings:0000", "folder:0001", "operation:0002", "schema:0003");
            assertThat(firstKeys).isEqualTo(secondKeys);

            OpenApiImport multi = decodeYaml("""
                    openapi: "3.0.3"
                    info:
                      title: 多方法
                      version: "1.0.0"
                    paths:
                      /pets:
                        post:
                          responses: {"201": {description: created}}
                        get:
                          responses: {"200": {description: ok}}
                        delete:
                          responses: {"204": {description: deleted}}
                    """);
            List<String> methodsByKey = multi.objects().stream()
                    .filter(object -> object.kind() == ObjectKind.OPERATION)
                    .map(object -> object.orderKey() + "=" + object.payload().at("/contract/method").asText())
                    .toList();
            assertThat(methodsByKey).containsExactly("0001=DELETE", "0002=GET", "0003=POST");
        }

        @Test
        void pathItemLevelParametersAreMergedIntoOperations() {
            OpenApiImport result = decodeYaml("""
                    openapi: "3.0.3"
                    info:
                      title: 合并
                      version: "1.0.0"
                    paths:
                      /pets/{id}:
                        parameters:
                          - in: path
                            name: id
                            required: true
                            schema: {type: string}
                        get:
                          parameters:
                            - in: query
                              name: full
                              schema: {type: boolean}
                          responses:
                            "200": {description: ok}
                    """);

            JsonNode parameters = single(result, ObjectKind.OPERATION).payload().at("/contract/parameters");
            assertThat(parameters.size()).isEqualTo(2);
            assertThat(parameters.get(0).get("name").asText()).isEqualTo("id");
            assertThat(parameters.get(1).get("name").asText()).isEqualTo("full");
        }

        @Test
        void webhooksSectionReportsWarningWithPointer() {
            OpenApiImport result = decodeYaml("""
                    openapi: 3.1.0
                    info:
                      title: Webhook 演示
                      version: "1.0.0"
                    webhooks:
                      order-updated:
                        post:
                          responses:
                            "200": {description: ok}
                    paths: {}
                    """);

            assertThat(result.operationCount()).isZero();
            assertThat(result.losses()).anySatisfy(loss -> {
                assertThat(loss.severity()).isEqualTo(ImportLoss.SEVERITY_WARNING);
                assertThat(loss.pointer()).isEqualTo("/webhooks");
                assertThat(loss.reason()).isEqualTo("WEBHOOKS_UNSUPPORTED");
            });
        }

        @Test
        void externalRefReportsWarningWithPointer() {
            OpenApiImport result = decodeYaml("""
                    openapi: "3.0.3"
                    info:
                      title: 外链引用
                      version: "1.0.0"
                    components:
                      schemas:
                        Order:
                          type: object
                          properties:
                            money:
                              $ref: common.yaml#/components/schemas/Money
                    paths: {}
                    """);

            assertThat(result.losses()).anySatisfy(loss -> {
                assertThat(loss.reason()).isEqualTo("EXTERNAL_REF");
                assertThat(loss.pointer()).isEqualTo("/components/schemas/Order/properties/money/$ref");
                assertThat(loss.fallback()).contains("common.yaml");
            });
            assertThat(result.schemaCount()).isEqualTo(1);
        }

        @Test
        void unsupportedComponentSectionsReportWarnings() {
            OpenApiImport result = decodeYaml("""
                    openapi: "3.0.3"
                    info:
                      title: 组件降级
                      version: "1.0.0"
                    components:
                      schemas:
                        Ping: {type: string}
                      responses:
                        NotFound: {description: 未找到}
                      parameters: {}
                    paths: {}
                    """);

            List<String> pointers = result.losses().stream()
                    .filter(loss -> "COMPONENT_SECTION_UNSUPPORTED".equals(loss.reason()))
                    .map(ImportLoss::pointer)
                    .toList();
            assertThat(pointers).containsExactly("/components/responses", "/components/parameters");
            assertThat(result.schemaCount()).isEqualTo(1);
        }

        @Test
        void unknownTopLevelFieldsAreKeptInSettingsExtensions() {
            OpenApiImport result = decodeYaml("""
                    openapi: "3.0.3"
                    info:
                      title: 扩展
                      version: "1.0.0"
                    x-vendor-gateway:
                      mode: strict
                    paths: {}
                    """);

            IrObject settings = result.objects().get(0);
            assertThat(canonical(settings.payload().at("/extensions/x-vendor-gateway")))
                    .isEqualTo(canonical(MAPPER.createObjectNode().put("mode", "strict")));
        }

        @Test
        void infoExtraFieldsAreReported() {
            OpenApiImport result = decodeYaml("""
                    openapi: "3.0.3"
                    info:
                      title: 附带说明
                      description: 一段说明
                      version: "1.0.0"
                    paths: {}
                    """);

            assertThat(result.losses()).anySatisfy(loss -> {
                assertThat(loss.reason()).isEqualTo("INFO_FIELDS_DROPPED");
                assertThat(loss.pointer()).isEqualTo("/info");
                assertThat(loss.fallback()).contains("description");
            });
            assertThat(result.objects().get(0).payload().has("description")).isFalse();
        }

        @Test
        void rejectsMalformedDocuments() {
            // 非法 YAML
            assertThatThrownBy(() -> OpenApiCodec.decode("paths: [unclosed".getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(OpenApiParseException.class);
            // 根不是对象
            assertThatThrownBy(() -> OpenApiCodec.decode("[1,2,3]".getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(OpenApiParseException.class)
                    .hasMessageContaining("根必须是 JSON 对象");
            // 缺少 openapi 字段
            assertThatThrownBy(() -> decodeYaml("""
                    info: {title: 缺版本, version: "1.0.0"}
                    paths: {}
                    """))
                    .isInstanceOf(OpenApiParseException.class)
                    .hasMessageContaining("openapi");
            // 版本不是 3.x
            assertThatThrownBy(() -> decodeYaml("""
                    openapi: "2.0"
                    info: {title: 旧版, version: "1.0.0"}
                    paths: {}
                    """))
                    .isInstanceOf(OpenApiParseException.class)
                    .hasMessageContaining("3.x");
            // 缺少 paths
            assertThatThrownBy(() -> decodeYaml("""
                    openapi: "3.0.3"
                    info: {title: 缺路径, version: "1.0.0"}
                    """))
                    .isInstanceOf(OpenApiParseException.class)
                    .hasMessageContaining("paths");
            // 按统一的参数异常体系处理
            assertThatThrownBy(() -> OpenApiCodec.decode("paths: [unclosed".getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void rejectsMissingInfoTitle() {
            assertThatThrownBy(() -> decodeYaml("""
                    openapi: "3.0.3"
                    paths: {}
                    """))
                    .isInstanceOfSatisfying(OpenApiParseException.class,
                            e -> assertThat(e.pointer()).isEqualTo("/info"));

            assertThatThrownBy(() -> decodeYaml("""
                    openapi: "3.0.3"
                    info: {version: "1.0.0"}
                    paths: {}
                    """))
                    .isInstanceOfSatisfying(OpenApiParseException.class,
                            e -> assertThat(e.pointer()).isEqualTo("/info/title"));
        }

        @Test
        void emptyPathsImportsSettingsOnly() {
            OpenApiImport result = decodeYaml("""
                    openapi: "3.0.3"
                    info:
                      title: 空文档
                      version: "1.0.0"
                    paths: {}
                    """);

            assertThat(result.objects()).hasSize(1);
            assertThat(result.operationCount()).isZero();
            assertThat(result.losses()).isEmpty();
            assertThat(result.objects().get(0).kind()).isEqualTo(ObjectKind.SETTINGS);
        }
    }

    @Nested
    class RoundTrip {

        @Test
        void roundTripKeepsContractSemantics() throws IOException {
            JsonNode original = MAPPER.readTree(fixture("get-order.json"));
            OpenApiExport exported = OpenApiCodec.encode(OpenApiCodec.decode(fixture("get-order.json")).objects());
            JsonNode document = exported.document();

            assertThat(exported.losses()).noneMatch(loss -> ImportLoss.SEVERITY_BLOCKED.equals(loss.severity()));
            assertThat(document.get("openapi").asText()).isEqualTo("3.0.3");
            assertThat(document.at("/info/title").asText()).isEqualTo("订单服务");
            // info.version 属契约外字段但可无损保存，这里一并断言
            assertThat(document.at("/info/version").asText()).isEqualTo("1.0.0");
            assertThat(canonical(document.get("servers"))).isEqualTo(canonical(original.get("servers")));
            assertThat(canonical(document.get("security"))).isEqualTo(canonical(original.get("security")));
            assertThat(canonical(document.get("tags"))).isEqualTo(canonical(original.get("tags")));
            assertThat(canonical(document.at("/components/securitySchemes")))
                    .isEqualTo(canonical(original.at("/components/securitySchemes")));
            assertThat(canonical(document.at("/components/schemas/OrderView")))
                    .isEqualTo(canonical(original.at("/components/schemas/OrderView")));

            JsonNode get = document.at("/paths/~1orders~1{id}/get");
            assertThat(canonical(get.get("parameters")))
                    .isEqualTo(canonical(original.at("/paths/~1orders~1{id}/get/parameters")));
            assertThat(canonical(get.get("responses")))
                    .isEqualTo(canonical(original.at("/paths/~1orders~1{id}/get/responses")));
            assertThat(get.get("summary").asText()).isEqualTo("查询订单");
            assertThat(get.get("description").asText()).isEqualTo("只允许本人查询。需要订单读取权限。");
            assertThat(get.get("tags")).isEqualTo(MAPPER.createArrayNode().add("orders"));
            // 已知差异：operationId 在导入时作为损失丢弃
            assertThat(get.has("operationId")).isFalse();
        }

        @Test
        void encodeIsByteStableAcrossCallsAndForms() {
            List<IrObject> objects = OpenApiCodec.decode(fixture("get-order.json")).objects();

            String first = OpenApiCodec.toJsonString(OpenApiCodec.encode(objects).document());
            String second = OpenApiCodec.toJsonString(OpenApiCodec.encode(objects).document());
            assertThat(first).isEqualTo(second);

            // JSON 与 YAML 两形态导入后导出的文档树不含随机 ID，序列化应逐字节一致
            String fromYaml = OpenApiCodec.toJsonString(OpenApiCodec.encode(OpenApiCodec.decode(fixture("get-order.yaml")).objects()).document());
            assertThat(fromYaml).isEqualTo(first);
        }

        @Test
        void reimportOfExportedDocumentIsStable() {
            OpenApiImport first = OpenApiCodec.decode(fixture("get-order.json"));
            byte[] reexported = OpenApiCodec.toJsonString(OpenApiCodec.encode(first.objects()).document())
                    .getBytes(StandardCharsets.UTF_8);

            OpenApiImport second = OpenApiCodec.decode(reexported);
            assertThat(normalizedSignatures(second)).containsExactlyElementsOf(normalizedSignatures(first));
            // 已知差异（operationId）在首轮导入时已按损失清单丢弃，重复扫描必须零新增损失（docs/03 §2.2）
            assertThat(second.losses()).isEmpty();
        }
    }

    @Nested
    class Export {

        @Test
        void skipsUnsupportedKindsWithWarning() {
            OpenApiImport imported = OpenApiCodec.decode(fixture("get-order.json"));
            List<IrObject> objects = new ArrayList<>(imported.objects());
            IrObject document = IrObject.of(ObjectKind.DOCUMENT, ObjectId.newId(), null, "0100",
                    MAPPER.createObjectNode().put("title", "说明").put("body", "正文"));
            IrObject environment = IrObject.of(ObjectKind.ENVIRONMENT, ObjectId.newId(), null, "0101",
                    MAPPER.createObjectNode().put("name", "dev"));
            objects.add(document);
            objects.add(environment);

            OpenApiExport exported = OpenApiCodec.encode(objects);

            assertThat(exported.losses()).anySatisfy(loss -> {
                assertThat(loss.severity()).isEqualTo(ImportLoss.SEVERITY_WARNING);
                assertThat(loss.reason()).isEqualTo("KIND_NOT_EXPORTABLE");
                assertThat(loss.objectId()).isEqualTo(document.id().value());
            });
            assertThat(exported.losses()).anySatisfy(loss ->
                    assertThat(loss.objectId()).isEqualTo(environment.id().value()));
        }

        @Test
        void skipsNonHttpProtocolOperationWithWarning() {
            OpenApiImport imported = OpenApiCodec.decode(fixture("get-order.json"));
            IrObject operation = single(imported, ObjectKind.OPERATION);
            operation.payload().put("protocol", "ws");

            OpenApiExport exported = OpenApiCodec.encode(imported.objects());

            assertThat(exported.losses()).anySatisfy(loss -> {
                assertThat(loss.reason()).isEqualTo("PROTOCOL_NOT_EXPORTABLE");
                assertThat(loss.objectId()).isEqualTo(operation.id().value());
            });
            assertThat(exported.document().at("/paths/~1orders~1{id}").isObject()).isFalse();
        }

        @Test
        void duplicatePathMethodReportsBlockedAndKeepsDeterministicWinner() {
            OpenApiImport imported = OpenApiCodec.decode(fixture("get-order.json"));
            IrObject operation = single(imported, ObjectKind.OPERATION);
            List<IrObject> objects = new ArrayList<>(imported.objects());
            objects.add(IrObject.of(ObjectKind.OPERATION, ObjectId.newId(), operation.parentId(), "9999",
                    operation.payload().deepCopy()));

            OpenApiExport exported = OpenApiCodec.encode(objects);

            assertThat(exported.losses()).hasSize(1);
            assertThat(exported.losses().get(0).severity()).isEqualTo(ImportLoss.SEVERITY_BLOCKED);
            assertThat(exported.losses().get(0).reason()).isEqualTo("DUPLICATE_PATH_METHOD");
            // 保留 orderKey 较小的原对象
            assertThat(exported.losses().get(0).objectId()).isNotEqualTo(operation.id().value());
            assertThat(exported.document().at("/paths/~1orders~1{id}/get").isObject()).isTrue();
        }

        @Test
        void rejectsOperationWithoutMethodOrPath() {
            IrObject noContract = IrObject.of(ObjectKind.OPERATION, ObjectId.newId(), null, "0001",
                    MAPPER.createObjectNode().put("protocol", "http"));
            ObjectNode payloadWithMethodOnly = MAPPER.createObjectNode().put("protocol", "http");
            payloadWithMethodOnly.putObject("contract").put("method", "GET");
            IrObject noPath = IrObject.of(ObjectKind.OPERATION, ObjectId.newId(), null, "0001", payloadWithMethodOnly);
            ObjectNode payloadWithBadMethod = MAPPER.createObjectNode().put("protocol", "http");
            payloadWithBadMethod.putObject("contract").put("method", "QUERY").put("path", "/a");
            IrObject badMethod = IrObject.of(ObjectKind.OPERATION, ObjectId.newId(), null, "0001", payloadWithBadMethod);

            assertThatThrownBy(() -> OpenApiCodec.encode(List.of(noContract)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("contract");
            assertThatThrownBy(() -> OpenApiCodec.encode(List.of(noPath)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("contract.path");
            assertThatThrownBy(() -> OpenApiCodec.encode(List.of(badMethod)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("QUERY");
        }

        @Test
        void rejectsMultipleSettingsObjects() {
            IrObject settings = IrObject.of(ObjectKind.SETTINGS, ObjectId.newId(), null, "0000",
                    MAPPER.createObjectNode().put("title", "其一"));
            IrObject another = IrObject.of(ObjectKind.SETTINGS, ObjectId.newId(), null, "0001",
                    MAPPER.createObjectNode().put("title", "其二"));

            assertThatThrownBy(() -> OpenApiCodec.encode(List.of(settings, another)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("settings");
        }

        @Test
        void descriptionFileIsReportedAsExportLoss() {
            OpenApiImport imported = OpenApiCodec.decode(fixture("get-order.json"));
            IrObject operation = single(imported, ObjectKind.OPERATION);
            ((ObjectNode) operation.payload().get("manual")).put("descriptionFile", "./get-order.md");

            OpenApiExport exported = OpenApiCodec.encode(imported.objects());

            assertThat(exported.losses()).anySatisfy(loss -> {
                assertThat(loss.reason()).isEqualTo("DESCRIPTION_FILE_NOT_INLINED");
                assertThat(loss.pointer()).isEqualTo("/manual/descriptionFile");
                assertThat(loss.objectId()).isEqualTo(operation.id().value());
            });
            JsonNode get = exported.document().at("/paths/~1orders~1{id}/get");
            assertThat(get.get("summary").asText()).isEqualTo("查询订单");
            assertThat(get.has("description")).isTrue();
            assertThat(get.has("descriptionFile")).isFalse();
        }

        @Test
        void emptyObjectListProducesMinimalDocument() {
            OpenApiExport exported = OpenApiCodec.encode(List.of());

            assertThat(exported.losses()).isEmpty();
            assertThat(exported.document().get("openapi").asText()).isEqualTo("3.0.3");
            assertThat(exported.document().at("/info/title").asText()).isEqualTo("API");
            assertThat(exported.document().at("/info/version").asText()).isEqualTo("1.0.0");
            assertThat(exported.document().at("/paths").isObject()).isTrue();
            assertThat(exported.document().size()).isEqualTo(3);
        }
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static byte[] fixture(String name) {
        try (InputStream in = OpenApiCodecTest.class.getResourceAsStream("/openapi/" + name)) {
            if (in == null) {
                throw new IllegalStateException("缺少测试样例: " + name);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("读取测试样例失败: " + name, e);
        }
    }

    private static byte[] bytes(String content) {
        return content.getBytes(StandardCharsets.UTF_8);
    }

    private static OpenApiImport decodeYaml(String yaml) {
        return OpenApiCodec.decode(yaml.getBytes(StandardCharsets.UTF_8));
    }

    private static IrObject single(OpenApiImport result, ObjectKind kind) {
        List<IrObject> matches = result.objects().stream()
                .filter(object -> object.kind() == kind)
                .toList();
        assertThat(matches).hasSize(1);
        return matches.get(0);
    }

    /** RFC 8785 规范化文本，用于树级等价断言（键序无关）。 */
    private static String canonical(JsonNode node) {
        return CanonicalJson.canonicalizeToString(node);
    }

    /**
     * 对象签名：kind + orderKey + 规范化 payload（parentId 换算成父对象的 orderKey），
     * 消除两次导入间随机 ID 的差异。
     */
    private static List<String> normalizedSignatures(OpenApiImport result) {
        Map<ObjectId, String> orderKeyById = new HashMap<>();
        for (IrObject object : result.objects()) {
            orderKeyById.put(object.id(), object.orderKey());
        }
        List<String> signatures = new ArrayList<>();
        for (IrObject object : result.objects()) {
            ObjectNode payload = object.payload().deepCopy();
            if (object.parentId() == null) {
                payload.putNull("parentId");
            } else {
                payload.put("parentId", orderKeyById.get(object.parentId()));
            }
            signatures.add(object.kind() + "|" + object.orderKey() + "|" + canonical(payload));
        }
        Collections.sort(signatures);
        return signatures;
    }

    /** 损失签名：severity + pointer + reason，逐条匹配预期清单。 */
    private static List<String> lossSignatures(OpenApiImport result) {
        List<String> signatures = new ArrayList<>();
        for (ImportLoss loss : result.losses()) {
            signatures.add(loss.severity() + "|" + loss.pointer() + "|" + loss.reason());
        }
        Collections.sort(signatures);
        return signatures;
    }

    /** payload 文本字段断言的小工具，避免反复 get/asText。 */
    private static final class ObjectNodeAssert {

        private final JsonNode node;

        private ObjectNodeAssert(JsonNode node) {
            this.node = node;
        }

        static ObjectNodeAssert on(JsonNode node) {
            return new ObjectNodeAssert(node);
        }

        ObjectNodeAssert hasText(String field, String expected) {
            assertThat(node.path(field).isTextual()).as("字段 %s 应为字符串", field).isTrue();
            assertThat(node.path(field).textValue()).as("字段 %s", field).isEqualTo(expected);
            return this;
        }
    }
}
