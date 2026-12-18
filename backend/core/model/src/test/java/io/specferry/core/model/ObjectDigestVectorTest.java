package io.specferry.core.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ObjectDigest} 权威向量与边界（docs/01 §2、§4：对象摘要覆盖外层与全部可同步 payload，
 * 剔除运行期易变字段后按 RFC 8785 规范化取 SHA-256；根摘要对按 objectId 排序的活动对象
 * {@code [id,digest]} 数组规范化计算；删除写墓碑）。
 *
 * <p>样例对象等价于 contract/src/main/resources/contract/samples/operation-get-order.yaml。
 */
class ObjectDigestVectorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final ObjectId ID = ObjectId.of("114c65a9-e826-4240-be44-10a729b04e17");
    private static final ObjectId PARENT_ID = ObjectId.of("95899cd0-0335-4550-8827-02c77453b220");

    /**
     * 样例 operation 的完整摘要（irVersion/id/kind/parentId/orderKey + payload，剔除易变字段后规范化）。
     * 该值由权威 Java 实现计算得出，并用手工构造的规范化 JSON 文本经 sha256sum 独立复核一致。
     */
    private static final String SAMPLE_OPERATION_FULL_HEX =
            "adbe005c031774a5af82edcf4bd91f201edabba0bd25fefd88e482bbc9279a84";

    /**
     * 三对象根摘要向量：规范化数组为
     * {@code [["114c65a9-…","ca978112…"],["95899cd0-…","2e7d2c03…"],["b5373b17-…","3e23e816…"]]}
     * （对象按 id 升序、元素为 [id, digestHex]）。该值由该手工文本经 sha256sum 独立计算得出。
     */
    private static final String ROOT_THREE_OBJECTS_HEX =
            "92888524eb124fdedf536df653cebde70acce43db07b15ca389e01cb5ba16c5a";

    /** 墓碑摘要 = sha256("{\"deleted\":true}")（sha256sum 独立计算）。 */
    private static final String TOMBSTONE_HEX =
            "1b70b1c98c544d975c39049311ab1d24ed1d87aedc2874bdc946d39bd421b4b8";

    /** 空协作线根摘要 = sha256("[]")（sha256sum 独立计算）。 */
    private static final String EMPTY_ROOT_HEX =
            "4f53cda18c2baa0c0354bb5f9a3ecbe5ed12ab4d8e11ba873c2f11161202b945";

    @Test
    void fullDigestOfSampleOperationIsStable() {
        IrObject object = sampleOperation();

        assertThat(ObjectDigest.full(object).toHex()).isEqualTo(SAMPLE_OPERATION_FULL_HEX);
        // 幂等：同一对象重复计算结果一致
        assertThat(ObjectDigest.full(object)).isEqualTo(ObjectDigest.full(sampleOperation()));
    }

    @Test
    void digestIgnoresPayloadKeyOrderAndVolatileFields() {
        // payload 全部子对象按与样例相反的键序重建（内容完全一致），并混入 runtime/cursor/gitSha/ui
        // 易变字段（值任意不同）→ 摘要不变
        ObjectNode payload = MAPPER.createObjectNode();
        payload.putObject("runtime").put("elapsedMs", 999).put("startedAt", "2099-01-01T00:00:00Z");
        payload.put("cursor", "rev-424242");
        payload.put("gitSha", "ffffffffffffffffffffffffffffffffffffffff");
        payload.putObject("ui").put("expanded", true);

        ObjectNode contract = payload.putObject("contract");
        ObjectNode response200 = contract.putObject("responses").putObject("200");
        ObjectNode schema = response200.putObject("content").putObject("application/json").putObject("schema");
        schema.putObject("properties").putObject("id").put("type", "string");
        schema.put("type", "object");
        ObjectNode parameter = contract.putArray("parameters").addObject();
        parameter.putObject("schema").put("type", "string");
        parameter.put("required", true);
        parameter.put("name", "id");
        parameter.put("in", "path");
        contract.put("path", "/orders/{id}");
        contract.put("method", "GET");

        payload.putObject("manual").put("descriptionFile", "./get-order.md").put("summary", "查询订单");
        payload.put("protocol", "http");

        ObjectNode execution = payload.putObject("execution");
        execution.put("timeoutMs", 15000);
        execution.putObject("pathValues").put("id", "1001");
        ObjectNode header = execution.putArray("headers").addObject();
        header.put("enabled", true);
        header.put("value", "application/json");
        header.put("name", "Accept");
        header.put("id", "h1");
        execution.put("authRef", "secret:order-read");
        execution.put("baseUrl", "{{baseUrl}}");

        payload.putObject("provenance").put("key", "order-service:findOrder").put("source", "spring");
        payload.putObject("extensions");

        IrObject reordered = IrObject.of(ObjectKind.OPERATION, ID, PARENT_ID, "a100", payload);

        assertThat(ObjectDigest.full(reordered).toHex()).isEqualTo(SAMPLE_OPERATION_FULL_HEX);
    }

    @Test
    void digestChangesWhenManualSummaryChanges() {
        ObjectNode payload = samplePayload();
        ((ObjectNode) payload.path("manual")).put("summary", "查询订单（改）");

        IrObject changed = IrObject.of(ObjectKind.OPERATION, ID, PARENT_ID, "a100", payload);

        assertThat(ObjectDigest.full(changed).toHex()).isNotEqualTo(SAMPLE_OPERATION_FULL_HEX);
    }

    @Test
    void digestChangesWhenParentIdBecomesNull() {
        // parentId 变 null（根对象）→ 外层键变化 → 摘要必变
        IrObject root = IrObject.of(ObjectKind.OPERATION, ID, null, "a100", samplePayload());

        assertThat(root.isRoot()).isTrue();
        assertThat(ObjectDigest.full(root).toHex()).isNotEqualTo(SAMPLE_OPERATION_FULL_HEX);
    }

    @Test
    void rootDigestIsInsertionOrderIndependentAndMatchesVector() {
        ObjectId a = ID;
        ObjectId b = ObjectId.of("b5373b17-39c8-4314-a41e-04775011d04c");
        ObjectId c = PARENT_ID;
        Sha256Digest da = Sha256Digest.ofHex("ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb");
        Sha256Digest db = Sha256Digest.ofHex("3e23e8160039594a33894f6564e1b1348bbd7a0088d42c4acb73eeaed59c009d");
        Sha256Digest dc = Sha256Digest.ofHex("2e7d2c03a9507ae265ecf5b5356885a53393a2029d241394997265a1a25aefc6");

        Map<ObjectId, Sha256Digest> one = new HashMap<>();
        one.put(a, da);
        one.put(b, db);
        one.put(c, dc);
        Map<ObjectId, Sha256Digest> two = new LinkedHashMap<>();
        two.put(b, db);
        two.put(a, da);
        two.put(c, dc);

        assertThat(ObjectDigest.root(one)).isEqualTo(ObjectDigest.root(two));
        // 独立向量：手工构造的规范化数组文本 [[id,digest],…] 经 sha256sum 计算得出
        assertThat(ObjectDigest.root(one).toHex()).isEqualTo(ROOT_THREE_OBJECTS_HEX);
    }

    @Test
    void tombstoneMatchesSha256OfDeletedTrue() {
        assertThat(ObjectDigest.tombstone().toHex()).isEqualTo(TOMBSTONE_HEX);
        assertThat(ObjectDigest.tombstone())
                .isEqualTo(Sha256Digest.of("{\"deleted\":true}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void emptyRootMatchesSha256OfEmptyArray() {
        assertThat(ObjectDigest.emptyRoot().toHex()).isEqualTo(EMPTY_ROOT_HEX);
        assertThat(ObjectDigest.emptyRoot()).isEqualTo(Sha256Digest.of("[]".getBytes(StandardCharsets.UTF_8)));
    }

    /** 构造与 operation-get-order.yaml 等价的 payload（protocol/contract/manual/execution/provenance/extensions）。 */
    private static ObjectNode samplePayload() {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("protocol", "http");

        ObjectNode contract = payload.putObject("contract");
        contract.put("method", "GET");
        contract.put("path", "/orders/{id}");
        ObjectNode parameter = contract.putArray("parameters").addObject();
        parameter.put("in", "path");
        parameter.put("name", "id");
        parameter.put("required", true);
        parameter.putObject("schema").put("type", "string");
        ObjectNode response200 = contract.putObject("responses").putObject("200");
        ObjectNode schema = response200.putObject("content").putObject("application/json").putObject("schema");
        schema.put("type", "object");
        schema.putObject("properties").putObject("id").put("type", "string");

        ObjectNode manual = payload.putObject("manual");
        manual.put("summary", "查询订单");
        manual.put("descriptionFile", "./get-order.md");

        ObjectNode execution = payload.putObject("execution");
        execution.put("baseUrl", "{{baseUrl}}");
        execution.put("authRef", "secret:order-read");
        ObjectNode header = execution.putArray("headers").addObject();
        header.put("id", "h1");
        header.put("name", "Accept");
        header.put("value", "application/json");
        header.put("enabled", true);
        execution.putObject("pathValues").put("id", "1001");
        execution.put("timeoutMs", 15000);

        ObjectNode provenance = payload.putObject("provenance");
        provenance.put("source", "spring");
        provenance.put("key", "order-service:findOrder");

        payload.putObject("extensions");
        return payload;
    }

    private static IrObject sampleOperation() {
        return IrObject.of(ObjectKind.OPERATION, ID, PARENT_ID, "a100", samplePayload());
    }
}
