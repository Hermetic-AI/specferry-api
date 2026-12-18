package io.specferry.core.merge;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.CanonicalJson;
import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * docs/01 §6「合并规则与验收」验收向量：
 * 「B=40，GET /orders/{id} 且摘要说明为『查询』。H 改成 /v2/orders/{id}，R=41 说明改为
 * 『按编号查询』。预览应只有各自缺失的一处修改。」
 */
class ThreeWayMergeAcceptanceVectorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final ObjectId OPERATION_ID =
            ObjectId.of("114c65a9-e826-4240-be44-10a729b04e17");

    /** 基线 rev=40：GET /orders/{id}，摘要说明「查询」，其余字段合并后必须原样保留。 */
    private static final String BASE_PAYLOAD = """
            {
              "protocol": "http",
              "contract": {
                "method": "GET",
                "path": "/orders/{id}",
                "parameters": [
                  {"in": "path", "name": "id", "required": true, "schema": {"type": "integer"}}
                ],
                "responses": {
                  "200": {"content": {"application/json": {"schema": {"type": "object"}}}}
                }
              },
              "manual": {"summary": "查询"}
            }
            """;

    /** 本地 H：只改路径。 */
    private static final String LOCAL_PAYLOAD = """
            {
              "protocol": "http",
              "contract": {
                "method": "GET",
                "path": "/v2/orders/{id}",
                "parameters": [
                  {"in": "path", "name": "id", "required": true, "schema": {"type": "integer"}}
                ],
                "responses": {
                  "200": {"content": {"application/json": {"schema": {"type": "object"}}}}
                }
              },
              "manual": {"summary": "查询"}
            }
            """;

    /** 远端 R=41：只改说明。 */
    private static final String REMOTE_PAYLOAD = """
            {
              "protocol": "http",
              "contract": {
                "method": "GET",
                "path": "/orders/{id}",
                "parameters": [
                  {"in": "path", "name": "id", "required": true, "schema": {"type": "integer"}}
                ],
                "responses": {
                  "200": {"content": {"application/json": {"schema": {"type": "object"}}}}
                }
              },
              "manual": {"summary": "按编号查询"}
            }
            """;

    @Test
    void acceptanceVectorMergesPathAndSummaryWithZeroConflicts() throws JsonProcessingException {
        Map<ObjectId, ObjectNode> base = Map.of(OPERATION_ID, json(BASE_PAYLOAD));
        Map<ObjectId, ObjectNode> local = Map.of(OPERATION_ID, json(LOCAL_PAYLOAD));
        Map<ObjectId, ObjectNode> remote = Map.of(OPERATION_ID, json(REMOTE_PAYLOAD));

        MergeResult result = ThreeWayMerge.mergeObjects(base, local, remote);

        assertThat(result.conflicts()).isEmpty();
        JsonNode merged = result.merged().get(OPERATION_ID);
        assertThat(merged.at("/contract/path").asText()).isEqualTo("/v2/orders/{id}");
        assertThat(merged.at("/manual/summary").asText()).isEqualTo("按编号查询");
        // 其余字段不动：方法、参数、响应与协议全部保留基线值
        assertThat(merged.at("/contract/method").asText()).isEqualTo("GET");
        assertThat(CanonicalJson.canonicalizeToString(merged.at("/contract/parameters")))
                .isEqualTo(CanonicalJson.canonicalizeToString(json(BASE_PAYLOAD).at("/contract/parameters")));
        assertThat(CanonicalJson.canonicalizeToString(merged.at("/contract/responses")))
                .isEqualTo(CanonicalJson.canonicalizeToString(json(BASE_PAYLOAD).at("/contract/responses")));
        assertThat(merged.at("/protocol").asText()).isEqualTo("http");
        // 整体与预期 payload 规范化相等
        assertThat(CanonicalJson.canonicalizeToString(merged))
                .isEqualTo(CanonicalJson.canonicalizeToString(MAPPER.readTree("""
                        {
                          "protocol": "http",
                          "contract": {
                            "method": "GET",
                            "path": "/v2/orders/{id}",
                            "parameters": [
                              {"in": "path", "name": "id", "required": true, "schema": {"type": "integer"}}
                            ],
                            "responses": {
                              "200": {"content": {"application/json": {"schema": {"type": "object"}}}}
                            }
                          },
                          "manual": {"summary": "按编号查询"}
                        }
                        """)));

        // mergeNode 单对象入口与集合级入口结果一致
        MergeResult viaNode = ThreeWayMerge.mergeNode(
                json(BASE_PAYLOAD), json(LOCAL_PAYLOAD), json(REMOTE_PAYLOAD), OPERATION_ID.value());
        assertThat(viaNode.conflicts()).isEmpty();
        assertThat(viaNode.merged().get(OPERATION_ID)).isEqualTo(merged);
    }

    @Test
    void repeatedMergeIsCanonicallyStable() throws JsonProcessingException {
        Map<ObjectId, ObjectNode> base = Map.of(OPERATION_ID, json(BASE_PAYLOAD));
        Map<ObjectId, ObjectNode> local = Map.of(OPERATION_ID, json(LOCAL_PAYLOAD));
        Map<ObjectId, ObjectNode> remote = Map.of(OPERATION_ID, json(REMOTE_PAYLOAD));

        MergeResult first = ThreeWayMerge.mergeObjects(base, local, remote);
        MergeResult second = ThreeWayMerge.mergeObjects(base, local, remote);
        assertThat(canonicalPayloads(first)).isEqualTo(canonicalPayloads(second));

        // 输入键序打乱（语义不变）后输出仍规范化相等
        MergeResult reordered = ThreeWayMerge.mergeObjects(base,
                Map.of(OPERATION_ID, reorderedCopy(json(LOCAL_PAYLOAD))),
                Map.of(OPERATION_ID, reorderedCopy(json(REMOTE_PAYLOAD))));
        assertThat(canonicalPayloads(reordered)).isEqualTo(canonicalPayloads(first));

        MergeResult nodeFirst = ThreeWayMerge.mergeNode(
                json(BASE_PAYLOAD), json(LOCAL_PAYLOAD), json(REMOTE_PAYLOAD), OPERATION_ID.value());
        MergeResult nodeSecond = ThreeWayMerge.mergeNode(
                json(BASE_PAYLOAD), json(LOCAL_PAYLOAD), json(REMOTE_PAYLOAD), OPERATION_ID.value());
        assertThat(canonicalPayloads(nodeFirst)).isEqualTo(canonicalPayloads(nodeSecond));
    }

    // ------------------------------------------------------------------
    // 测试工具
    // ------------------------------------------------------------------

    private static ObjectNode json(String json) throws JsonProcessingException {
        return (ObjectNode) MAPPER.readTree(json);
    }

    /** 顶层与 manual 键序倒置的等价副本，用于验证键序无关。 */
    private static ObjectNode reorderedCopy(ObjectNode source) {
        ObjectNode copy = MAPPER.createObjectNode();
        copy.set("manual", ((ObjectNode) source.get("manual")).deepCopy());
        source.fieldNames().forEachRemaining(name -> {
            if (!"manual".equals(name)) {
                copy.set(name, source.get(name).deepCopy());
            }
        });
        return copy;
    }

    private static Map<ObjectId, String> canonicalPayloads(MergeResult result) {
        Map<ObjectId, String> payloads = new LinkedHashMap<>();
        List<ObjectId> ids = new ArrayList<>(result.merged().keySet());
        ids.sort((a, b) -> a.value().compareTo(b.value()));
        ids.forEach(id -> payloads.put(id, CanonicalJson.canonicalizeToString(result.merged().get(id))));
        return payloads;
    }
}
