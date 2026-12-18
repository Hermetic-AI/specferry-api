package io.specferry.core.merge;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.CanonicalJson;
import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 对象集合级三方合并用例：docs/01 §6 表格「删除对未变写墓碑」「删除对修改、同 ID 不同新增都阻断」
 * 与「合并结果里该对象缺席（写墓碑由调用方根据缺席判定）」的约定。
 */
class ThreeWayMergeObjectsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final ObjectId OPERATION_ID =
            ObjectId.of("114c65a9-e826-4240-be44-10a729b04e17");
    private static final ObjectId SCHEMA_ID =
            ObjectId.of("b5373b17-39c8-4314-a41e-04775011d04c");
    private static final ObjectId FOLDER_ID =
            ObjectId.of("95899cd0-0335-4550-8827-02c77453b220");
    private static final ObjectId EXAMPLE_ID =
            ObjectId.of("0d0f5c16-9c40-4d63-b760-52d51a357f5d");

    // ------------------------------------------------------------------
    // 删除语义：缺席即删除意图生效（墓碑由调用方写）
    // ------------------------------------------------------------------

    /** 仅 base 有且一侧删除、另一侧未变：删除意图生效，对象缺席且无冲突（两个方向对称）。 */
    @Test
    void deleteIntentAgainstUnchangedOtherSideLeavesAbsent() throws JsonProcessingException {
        Map<ObjectId, ObjectNode> base = Map.of(OPERATION_ID, payload("{\"summary\":\"查询\"}"));
        Map<ObjectId, ObjectNode> localDeleted = Map.of();
        Map<ObjectId, ObjectNode> remoteUnchanged =
                Map.of(OPERATION_ID, payload("{\"summary\":\"查询\"}"));

        MergeResult localDeletes = ThreeWayMerge.mergeObjects(base, localDeleted, remoteUnchanged);
        assertThat(localDeletes.conflicts()).isEmpty();
        assertThat(localDeletes.merged()).doesNotContainKey(OPERATION_ID);

        Map<ObjectId, ObjectNode> localUnchanged =
                Map.of(OPERATION_ID, payload("{\"summary\":\"查询\"}"));
        Map<ObjectId, ObjectNode> remoteDeleted = Map.of();

        MergeResult remoteDeletes = ThreeWayMerge.mergeObjects(base, localUnchanged, remoteDeleted);
        assertThat(remoteDeletes.conflicts()).isEmpty();
        assertThat(remoteDeletes.merged()).doesNotContainKey(OPERATION_ID);
    }

    /** 双端同删：对象缺席，无冲突，无需人工介入。 */
    @Test
    void bothSidesDeletedLeaveAbsent() throws JsonProcessingException {
        MergeResult result = ThreeWayMerge.mergeObjects(
                Map.of(OPERATION_ID, payload("{\"summary\":\"查询\"}")),
                Map.of(),
                Map.of());

        assertThat(result.conflicts()).isEmpty();
        assertThat(result.merged()).doesNotContainKey(OPERATION_ID);
    }

    /** 删除对修改：阻断；记对象级冲突（pointer=null），merged 保留基线对象供预览。 */
    @Test
    void deleteAgainstModifyBlockedKeepingBaseObject() throws JsonProcessingException {
        MergeResult result = ThreeWayMerge.mergeObjects(
                Map.of(OPERATION_ID, payload("{\"summary\":\"查询\"}")),
                Map.of(),
                Map.of(OPERATION_ID, payload("{\"summary\":\"按编号查询\"}")));

        assertThat(result.conflicts())
                .containsExactly(new MergeConflict(OPERATION_ID.value(), null));
        assertThat(result.merged()).containsKey(OPERATION_ID);
        assertThat(CanonicalJson.canonicalizeToString(result.merged().get(OPERATION_ID)))
                .isEqualTo(CanonicalJson.canonicalizeToString(payload("{\"summary\":\"查询\"}")));
    }

    // ------------------------------------------------------------------
    // 新增语义
    // ------------------------------------------------------------------

    /** base 与另一侧都无而一侧有：新增原样进入 merged（两个方向）。 */
    @Test
    void singleSideNewObjectMerged() throws JsonProcessingException {
        ObjectNode schemaPayload = payload("{\"name\":\"order\"}");

        MergeResult localAdds = ThreeWayMerge.mergeObjects(
                Map.of(), Map.of(SCHEMA_ID, schemaPayload), Map.of());
        assertThat(localAdds.conflicts()).isEmpty();
        assertThat(CanonicalJson.canonicalizeToString(localAdds.merged().get(SCHEMA_ID)))
                .isEqualTo(CanonicalJson.canonicalizeToString(schemaPayload));

        MergeResult remoteAdds = ThreeWayMerge.mergeObjects(
                Map.of(), Map.of(), Map.of(SCHEMA_ID, schemaPayload));
        assertThat(remoteAdds.conflicts()).isEmpty();
        assertThat(remoteAdds.merged()).containsKey(SCHEMA_ID);
    }

    /** 双端新增同一对象（键序不同但规范化相等）：收敛为一份，无冲突。 */
    @Test
    void bothAddIdenticalNewObjectMerged() throws JsonProcessingException {
        MergeResult result = ThreeWayMerge.mergeObjects(
                Map.of(),
                Map.of(SCHEMA_ID, payload("{\"name\":\"order\",\"dialect\":\"json\"}")),
                Map.of(SCHEMA_ID, payload("{\"dialect\":\"json\",\"name\":\"order\"}")));

        assertThat(result.conflicts()).isEmpty();
        assertThat(result.merged()).containsOnlyKeys(SCHEMA_ID);
        assertThat(CanonicalJson.canonicalizeToString(result.merged().get(SCHEMA_ID)))
                .isEqualTo("{\"dialect\":\"json\",\"name\":\"order\"}");
    }

    /** 同 ID 双端新增不同值：阻断；基线缺失 → merged 缺席，人工选边或复制为新对象。 */
    @Test
    void bothAddDifferentNewObjectsBlockedAndAbsent() throws JsonProcessingException {
        MergeResult result = ThreeWayMerge.mergeObjects(
                Map.of(),
                Map.of(SCHEMA_ID, payload("{\"name\":\"order-local\"}")),
                Map.of(SCHEMA_ID, payload("{\"name\":\"order-remote\"}")));

        assertThat(result.conflicts())
                .containsExactly(new MergeConflict(SCHEMA_ID.value(), null));
        assertThat(result.merged()).doesNotContainKey(SCHEMA_ID);
    }

    // ------------------------------------------------------------------
    // 跨对象独立性
    // ------------------------------------------------------------------

    /** 一个对象字段级合并、一个删除生效、两个各自新增：互不影响，零冲突。 */
    @Test
    void crossObjectsDoNotInterfere() throws JsonProcessingException {
        Map<ObjectId, ObjectNode> base = objects(
                entry(OPERATION_ID, "{\"f1\":\"b\",\"f2\":\"b\"}"),
                entry(FOLDER_ID, "{\"v\":\"b\"}"));
        Map<ObjectId, ObjectNode> local = objects(
                entry(OPERATION_ID, "{\"f1\":\"local\",\"f2\":\"b\"}"),
                entry(EXAMPLE_ID, "{\"name\":\"本地新增示例\"}"));
        Map<ObjectId, ObjectNode> remote = objects(
                entry(OPERATION_ID, "{\"f1\":\"b\",\"f2\":\"remote\"}"),
                entry(FOLDER_ID, "{\"v\":\"b\"}"),
                entry(SCHEMA_ID, "{\"name\":\"远端新增模型\"}"));

        MergeResult result = ThreeWayMerge.mergeObjects(base, local, remote);

        assertThat(result.conflicts()).isEmpty();
        assertThat(CanonicalJson.canonicalizeToString(result.merged().get(OPERATION_ID)))
                .isEqualTo("{\"f1\":\"local\",\"f2\":\"remote\"}");
        // 仅 base 有 + 远端未变 → 本地删除意图生效，缺席
        assertThat(result.merged()).doesNotContainKey(FOLDER_ID);
        assertThat(result.merged()).containsKeys(SCHEMA_ID, EXAMPLE_ID);
    }

    /** 多处冲突全部收集、不抛异常：对象内两个 Pointer 冲突 + 另一对象对象级冲突。 */
    @Test
    void multipleConflictsCollectedWithoutThrowing() throws JsonProcessingException {
        Map<ObjectId, ObjectNode> base = objects(
                entry(OPERATION_ID, "{\"k1\":\"b1\",\"k2\":\"b2\"}"),
                entry(SCHEMA_ID, "{\"name\":\"b\"}"));
        Map<ObjectId, ObjectNode> local = objects(
                entry(OPERATION_ID, "{\"k1\":\"l1\",\"k2\":\"l2\"}"));
        Map<ObjectId, ObjectNode> remote = objects(
                entry(OPERATION_ID, "{\"k1\":\"r1\",\"k2\":\"r2\"}"),
                entry(SCHEMA_ID, "{\"name\":\"r\"}"));

        MergeResult result = ThreeWayMerge.mergeObjects(base, local, remote);

        assertThat(result.conflicts()).hasSize(3);
        assertThat(result.conflicts())
                .contains(new MergeConflict(OPERATION_ID.value(), "/k1"),
                          new MergeConflict(OPERATION_ID.value(), "/k2"),
                          new MergeConflict(SCHEMA_ID.value(), null));
        // 预览仍给出可合并部分：冲突键保留基线值；对象级冲突（删除对修改）保留基线对象供预览
        assertThat(result.merged().get(OPERATION_ID).get("k1").asText()).isEqualTo("b1");
        assertThat(result.merged().get(OPERATION_ID).get("k2").asText()).isEqualTo("b2");
        assertThat(CanonicalJson.canonicalizeToString(result.merged().get(SCHEMA_ID)))
                .isEqualTo(CanonicalJson.canonicalizeToString(payload("{\"name\":\"b\"}")));
    }

    // ------------------------------------------------------------------
    // 测试工具
    // ------------------------------------------------------------------

    private static ObjectNode payload(String json) throws JsonProcessingException {
        return (ObjectNode) MAPPER.readTree(json);
    }

    private static Map<ObjectId, ObjectNode> objects(Entry... entries) throws JsonProcessingException {
        Map<ObjectId, ObjectNode> map = new HashMap<>();
        for (Entry entry : entries) {
            map.put(entry.id, payload(entry.json));
        }
        return map;
    }

    private record Entry(ObjectId id, String json) {
    }

    private static Entry entry(ObjectId id, String json) {
        return new Entry(id, json);
    }
}
