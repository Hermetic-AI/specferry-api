package io.specferry.core.merge;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.CanonicalJson;
import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 节点级（JSON Pointer 递归）三方合并用例：docs/01 §6「L=B → R，R=B → L，L=R → L，否则下钻或
 * 冲突」与「缺失、显式 null、空串分开表示」。
 */
class ThreeWayMergeNodeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 与 core:model 测试一致的固定 UUID v4。 */
    private static final String OPERATION_ID = "114c65a9-e826-4240-be44-10a729b04e17";

    private static final ObjectId ID = ObjectId.of(OPERATION_ID);

    // ------------------------------------------------------------------
    // 规则一：L=B → R；R=B → L；L=R → L
    // ------------------------------------------------------------------

    @Test
    void localUnchangedTakesRemote() throws JsonProcessingException {
        MergeResult result = merge("{\"a\":1,\"b\":2}", "{\"a\":1,\"b\":2}", "{\"a\":1,\"b\":3}");

        assertThat(result.conflicts()).isEmpty();
        JsonNode merged = result.merged().get(ID);
        assertThat(merged.get("a").asInt()).isEqualTo(1);
        assertThat(merged.get("b").asInt()).isEqualTo(3);
    }

    @Test
    void remoteUnchangedTakesLocal() throws JsonProcessingException {
        MergeResult result = merge("{\"a\":1,\"b\":2}", "{\"a\":9,\"b\":2}", "{\"a\":1,\"b\":2}");

        assertThat(result.conflicts()).isEmpty();
        JsonNode merged = result.merged().get(ID);
        assertThat(merged.get("a").asInt()).isEqualTo(9);
        assertThat(merged.get("b").asInt()).isEqualTo(2);
    }

    @Test
    void bothChangedToSameValueConverges() throws JsonProcessingException {
        MergeResult result = merge("{\"a\":1}", "{\"a\":2}", "{\"a\":2}");

        assertThat(result.conflicts()).isEmpty();
        assertThat(result.merged().get(ID).get("a").asInt()).isEqualTo(2);
    }

    /** 相等判定走规范化：数值写法（1 与 1.0）与对象键序无关。 */
    @Test
    void canonicalEqualityNumericAndKeyOrderNoConflict() throws JsonProcessingException {
        MergeResult numeric = merge("{\"v\":1}", "{\"v\":2}", "{\"v\":1.0}");
        assertThat(numeric.conflicts()).isEmpty();
        assertThat(numeric.merged().get(ID).get("v").asText()).isEqualTo("2");

        MergeResult keyOrder = merge("{\"x\":1,\"y\":2}", "{\"y\":2,\"x\":1}", "{\"x\":1,\"y\":3}");
        assertThat(keyOrder.conflicts()).isEmpty();
        assertThat(keyOrder.merged().get(ID).get("y").asInt()).isEqualTo(3);
    }

    // ------------------------------------------------------------------
    // 规则四：下钻与冲突
    // ------------------------------------------------------------------

    /** 根级标量三方不同：冲突在根，pointer 为空串；无对象上下文时 objectId 为 null。 */
    @Test
    void rootScalarConflictRecordsEmptyPointerWithoutObjectContext()
            throws JsonProcessingException {
        MergeResult result = ThreeWayMerge.mergeNode(
                MAPPER.readTree("\"base\""), MAPPER.readTree("\"local\""),
                MAPPER.readTree("\"remote\""), null);

        assertThat(result.conflicts()).hasSize(1);
        assertThat(result.conflicts().get(0).objectId()).isNull();
        assertThat(result.conflicts().get(0).pointer()).isEmpty();
        // 根为标量无法进入以 ObjectId→ObjectNode 为键的 merged，仅冲突可回溯
        assertThat(result.merged()).isEmpty();
    }

    /** 一侧删除、另一侧修改：删除对修改阻断（docs/01 §6 表格），冲突处保留基线值。 */
    @Test
    void deleteAgainstModifyConflictsKeepingBaseValue() throws JsonProcessingException {
        MergeResult result = merge(
                "{\"manual\":{\"summary\":\"查询\"}}",
                "{}",
                "{\"manual\":{\"summary\":\"按编号查询\"}}");

        assertThat(result.conflicts()).containsExactly(new MergeConflict(OPERATION_ID, "/manual"));
        assertThat(result.merged().get(ID).at("/manual/summary").asText()).isEqualTo("查询");
    }

    /** 删除的三种安静场景：一侧删除另一侧未变、对称、双端同删，键都以缺席生效且无冲突。 */
    @Test
    void quietDeletionScenarios() throws JsonProcessingException {
        MergeResult localDeletes = merge("{\"k\":1}", "{}", "{\"k\":1}");
        assertThat(localDeletes.conflicts()).isEmpty();
        assertThat(localDeletes.merged().get(ID).has("k")).isFalse();

        MergeResult remoteDeletes = merge("{\"k\":1}", "{\"k\":1}", "{}");
        assertThat(remoteDeletes.conflicts()).isEmpty();
        assertThat(remoteDeletes.merged().get(ID).has("k")).isFalse();

        MergeResult bothDelete = merge("{\"k\":1}", "{}", "{}");
        assertThat(bothDelete.conflicts()).isEmpty();
        assertThat(bothDelete.merged().get(ID).has("k")).isFalse();
    }

    @Test
    void addSameValueOnBothSidesMergesQuietly() throws JsonProcessingException {
        MergeResult result = merge("{}", "{\"k\":\"x\"}", "{\"k\":\"x\"}");

        assertThat(result.conflicts()).isEmpty();
        assertThat(result.merged().get(ID).get("k").asText()).isEqualTo("x");
    }

    /** 双端同位新增不同值：冲突且基线缺失，该键在 merged 中缺席（调用方人工选边）。 */
    @Test
    void addDifferentValuesOnBothSidesConflictsAndOmitsKey() throws JsonProcessingException {
        MergeResult result = merge("{}", "{\"k\":\"x\"}", "{\"k\":\"y\"}");

        assertThat(result.conflicts()).containsExactly(new MergeConflict(OPERATION_ID, "/k"));
        assertThat(result.merged().get(ID).has("k")).isFalse();
    }

    // ------------------------------------------------------------------
    // 三态：缺失 / 显式 null / 空串
    // ------------------------------------------------------------------

    /** 对照：null 是值（一侧置 null 另一侧未变 → 显式 null 生效），缺失是删除（键缺席）。 */
    @Test
    void explicitNullIsValueWhileMissingIsAbsence() throws JsonProcessingException {
        MergeResult nullWins = merge("{\"k\":1}", "{\"k\":null}", "{\"k\":1}");
        assertThat(nullWins.conflicts()).isEmpty();
        assertThat(nullWins.merged().get(ID).get("k").isNull()).isTrue();

        MergeResult deleteWins = merge("{\"k\":1}", "{}", "{\"k\":1}");
        assertThat(deleteWins.conflicts()).isEmpty();
        assertThat(deleteWins.merged().get(ID).has("k")).isFalse();
    }

    /** 一侧置 null、另一侧改值：null 是值而非缺失，走到「三方两两不同」判冲突。 */
    @Test
    void nullAgainstModifiedValueConflicts() throws JsonProcessingException {
        MergeResult result = merge(
                "{\"manual\":{\"summary\":\"查询\"}}",
                "{\"manual\":{\"summary\":null}}",
                "{\"manual\":{\"summary\":\"按编号查询\"}}");

        assertThat(result.conflicts())
                .containsExactly(new MergeConflict(OPERATION_ID, "/manual/summary"));
        assertThat(result.merged().get(ID).at("/manual/summary").asText()).isEqualTo("查询");
    }

    /** 空串与缺失、显式 null 都不同：空串是一个普通值，可以正常胜出。 */
    @Test
    void emptyStringDistinctFromMissingAndNull() throws JsonProcessingException {
        // 清空为空串 vs 另一侧未变 → 空串生效（若是删除则键会缺席）
        MergeResult cleared = merge("{\"k\":\"查询\"}", "{\"k\":\"\"}", "{\"k\":\"查询\"}");
        assertThat(cleared.conflicts()).isEmpty();
        JsonNode mergedKey = cleared.merged().get(ID).get("k");
        assertThat(mergedKey.isTextual()).isTrue();
        assertThat(mergedKey.asText()).isEmpty();

        // 基线是显式 null、本地改成空串、远端未变 → 空串照常生效
        MergeResult fromNull = merge("{\"k\":null}", "{\"k\":\"\"}", "{\"k\":null}");
        assertThat(fromNull.conflicts()).isEmpty();
        assertThat(fromNull.merged().get(ID).get("k").asText()).isEmpty();

        // 基线缺失、本地补空串、远端缺失未变 → 新增空串
        MergeResult addedEmpty = merge("{}", "{\"k\":\"\"}", "{}");
        assertThat(addedEmpty.conflicts()).isEmpty();
        assertThat(addedEmpty.merged().get(ID).get("k").asText()).isEmpty();
    }

    // ------------------------------------------------------------------
    // 数组：无稳定 ID 整段冲突；相等或单侧未变取未变侧/公共值
    // ------------------------------------------------------------------

    /** 双方都改数组（含改顺序成环）：整段冲突，不猜合并（docs/01 §6 表格）。 */
    @Test
    void arrayBothReorderedConflictsAsWholeSegment() throws JsonProcessingException {
        MergeResult result = merge(
                "{\"items\":[1,2,3]}", "{\"items\":[3,2,1]}", "{\"items\":[2,1,3]}");

        assertThat(result.conflicts()).containsExactly(new MergeConflict(OPERATION_ID, "/items"));
        assertThat(CanonicalJson.canonicalizeToString(result.merged().get(ID).get("items")))
                .isEqualTo("[1,2,3]");
    }

    /** 一侧重排 + 另一侧改值：成环且内容分叉，整段冲突（不猜合并）。 */
    @Test
    void arrayReorderAgainstValueChangeConflictsAsWholeSegment() throws JsonProcessingException {
        MergeResult result = merge(
                "{\"items\":[\"a\",\"b\"]}", "{\"items\":[\"b\",\"a\"]}", "{\"items\":[\"a\",\"c\"]}");

        assertThat(result.conflicts()).containsExactly(new MergeConflict(OPERATION_ID, "/items"));
        assertThat(CanonicalJson.canonicalizeToString(result.merged().get(ID).get("items")))
                .isEqualTo("[\"a\",\"b\"]");
    }

    /** 数组相等或单侧未变：按规则取未变侧/公共值，不冲突。 */
    @Test
    void arrayOneSidedChangeTakesChangedSide() throws JsonProcessingException {
        MergeResult remoteChanged = merge("{\"items\":[1,2]}", "{\"items\":[1,2]}", "{\"items\":[1,2,3]}");
        assertThat(remoteChanged.conflicts()).isEmpty();
        assertThat(CanonicalJson.canonicalizeToString(remoteChanged.merged().get(ID).get("items")))
                .isEqualTo("[1,2,3]");

        MergeResult bothSame = merge("{\"items\":[1,2]}", "{\"items\":[9]}", "{\"items\":[9]}");
        assertThat(bothSame.conflicts()).isEmpty();
        assertThat(CanonicalJson.canonicalizeToString(bothSame.merged().get(ID).get("items")))
                .isEqualTo("[9]");
    }

    // ------------------------------------------------------------------
    // 对象下钻、冲突 Pointer 精确性、类型改变
    // ------------------------------------------------------------------

    @Test
    void nestedObjectsMergeRecursively() throws JsonProcessingException {
        MergeResult result = merge(
                "{\"api\":{\"a\":1,\"b\":2},\"top\":\"t\"}",
                "{\"api\":{\"a\":3,\"b\":2},\"top\":\"t\"}",
                "{\"api\":{\"a\":1,\"b\":9},\"top\":\"t\"}");

        assertThat(result.conflicts()).isEmpty();
        JsonNode merged = result.merged().get(ID);
        assertThat(merged.at("/api/a").asInt()).isEqualTo(3);
        assertThat(merged.at("/api/b").asInt()).isEqualTo(9);
        assertThat(merged.at("/top").asText()).isEqualTo("t");
    }

    /** docs/01 §6「并发改同一参数的类型」：冲突 Pointer 精确落在 /contract/parameters。 */
    @Test
    void conflictPointerPointsAtContractParameters() throws JsonProcessingException {
        MergeResult result = merge(
                """
                {"contract":{"path":"/orders/{id}","parameters":[
                  {"in":"path","name":"id","schema":{"type":"integer"}}]},"manual":{"summary":"查询"}}""",
                """
                {"contract":{"path":"/orders/{id}","parameters":[
                  {"in":"path","name":"id","schema":{"type":"long"}}]},"manual":{"summary":"查询"}}""",
                """
                {"contract":{"path":"/orders/{id}","parameters":[
                  {"in":"path","name":"id","schema":{"type":"int64"}}]},"manual":{"summary":"查询"}}""");

        assertThat(result.conflicts())
                .containsExactly(new MergeConflict(OPERATION_ID, "/contract/parameters"));
        JsonNode merged = result.merged().get(ID);
        // 预览保留基线参数数组，展示基线/本地/远端后人工选边或编辑
        assertThat(CanonicalJson.canonicalizeToString(merged.at("/contract/parameters")))
                .isEqualTo("[{\"in\":\"path\",\"name\":\"id\",\"schema\":{\"type\":\"integer\"}}]");
        assertThat(merged.at("/contract/path").asText()).isEqualTo("/orders/{id}");
        assertThat(merged.at("/manual/summary").asText()).isEqualTo("查询");
    }

    /** 任一侧类型改变（对象↔标量、对象↔数组）：不再下钻，按冲突处理。 */
    @Test
    void typeChangeConflictsInsteadOfMerging() throws JsonProcessingException {
        MergeResult objectToScalar = merge(
                "{\"k\":{\"deep\":1}}", "{\"k\":{\"deep\":2}}", "{\"k\":\"scalar\"}");
        assertThat(objectToScalar.conflicts())
                .containsExactly(new MergeConflict(OPERATION_ID, "/k"));
        assertThat(objectToScalar.merged().get(ID).at("/k/deep").asInt()).isEqualTo(1);

        MergeResult toArray = merge("{\"k\":{\"deep\":1}}", "{\"k\":[1]}", "{\"k\":{\"deep\":2}}");
        assertThat(toArray.conflicts()).containsExactly(new MergeConflict(OPERATION_ID, "/k"));

        MergeResult scalarPair = merge("{\"k\":1}", "{\"k\":\"a\"}", "{\"k\":true}");
        assertThat(scalarPair.conflicts()).containsExactly(new MergeConflict(OPERATION_ID, "/k"));
    }

    /** 冲突记录携带所属对象 ID；Pointer 键内 ~ 与 / 按 RFC 6901 转义。 */
    @Test
    void conflictCarriesOwningObjectIdAndEscapedPointer() throws JsonProcessingException {
        MergeResult result = merge(
                "{\"path/param~x\":1}", "{\"path/param~x\":2}", "{\"path/param~x\":3}");

        assertThat(result.conflicts())
                .containsExactly(new MergeConflict(OPERATION_ID, "/path~1param~0x"));
        assertThat(result.merged().get(ID).get("path/param~x").asInt()).isEqualTo(1);
    }

    /** 200 层深嵌套：两侧各改叶子一个键，正常递归到底且不爆栈。 */
    @Test
    void deepNestingTwoHundredLevelsRecursesSafely() throws JsonProcessingException {
        final int depth = 200;
        ObjectNode base = deepTree(depth);

        ObjectNode local = base.deepCopy();
        leafOf(local, depth).put("x", 2);
        ObjectNode remote = base.deepCopy();
        leafOf(remote, depth).put("y", 3);

        assertThatCode(() -> ThreeWayMerge.mergeNode(base, local, remote, OPERATION_ID))
                .doesNotThrowAnyException();

        MergeResult result = ThreeWayMerge.mergeNode(base, local, remote, OPERATION_ID);
        assertThat(result.conflicts()).isEmpty();
        ObjectNode mergedLeaf = leafOf(result.merged().get(ID), depth);
        assertThat(mergedLeaf.get("x").asInt()).isEqualTo(2);
        assertThat(mergedLeaf.get("y").asInt()).isEqualTo(3);
    }

    // ------------------------------------------------------------------
    // 测试工具
    // ------------------------------------------------------------------

    private static MergeResult merge(String base, String local, String remote)
            throws JsonProcessingException {
        return ThreeWayMerge.mergeNode(json(base), json(local), json(remote), OPERATION_ID);
    }

    private static ObjectNode json(String json) throws JsonProcessingException {
        return (ObjectNode) MAPPER.readTree(json);
    }

    /** 构造 depth 层嵌套：前 depth 层只有键 child，叶子层含键 x、y。 */
    private static ObjectNode deepTree(int depth) {
        ObjectNode leaf = JsonNodeFactory.instance.objectNode();
        leaf.put("x", 1);
        leaf.put("y", 1);
        ObjectNode cursor = leaf;
        for (int i = 0; i < depth; i++) {
            ObjectNode wrapper = JsonNodeFactory.instance.objectNode();
            wrapper.set("child", cursor);
            cursor = wrapper;
        }
        return cursor;
    }

    /** 沿 child 链下钻 depth 层，返回叶子节点。 */
    private static ObjectNode leafOf(JsonNode root, int depth) {
        JsonNode cursor = root;
        for (int i = 0; i < depth; i++) {
            cursor = cursor.get("child");
        }
        return (ObjectNode) cursor;
    }
}
