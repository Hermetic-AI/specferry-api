package io.specferry.apps.agent.sync;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.CanonicalJson;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectId;

import java.util.Map;

/**
 * 扁平形态 JSON 的包内工具（docs/01 §2「规范化」）。
 *
 * <p>基线快照（{@code baseline.json}）、plan 差量与工作区文件同构：外层固定五键
 * （{@code irVersion/id/kind/parentId/orderKey}）与 payload 平铺在同一层。
 * {@link io.specferry.core.model.IrObjectMapper} 只提供 {@code fromFlat} 方向，
 * {@link io.specferry.adapters.file.IrFileStore} 的反向组装是私有的，本类在 sync 包内补齐
 * {@code IrObject → 扁平 ObjectNode}，键覆盖顺序与 IrFileStore 落盘保持一致
 * （payload 先平铺，外层五键最后覆盖写入，防御 payload 误含外层键）。
 *
 * <p>另提供映射级 canonical 相等判定：两侧逐对象以
 * {@link CanonicalJson#canonicalizeToString} 比较（键序与数值写法无关），键集不同即不等。
 */
final class FlatObjects {

    private static final String KEY_IR_VERSION = "irVersion";
    private static final String KEY_ID = "id";
    private static final String KEY_KIND = "kind";
    private static final String KEY_PARENT_ID = "parentId";
    private static final String KEY_ORDER_KEY = "orderKey";

    private FlatObjects() {
    }

    /**
     * IrObject → 扁平 JSON：payload 平铺，外层五键最后覆盖写入。
     *
     * @param object IR 对象
     * @return 独立副本的扁平形态节点（与输入 payload 无共享）
     */
    static ObjectNode toFlat(IrObject object) {
        ObjectNode flat = object.payload().deepCopy();
        flat.put(KEY_IR_VERSION, object.irVersion());
        flat.put(KEY_ID, object.id().value());
        flat.put(KEY_KIND, object.kind().code());
        if (object.parentId() == null) {
            flat.putNull(KEY_PARENT_ID);
        } else {
            flat.put(KEY_PARENT_ID, object.parentId().value());
        }
        flat.put(KEY_ORDER_KEY, object.orderKey());
        return flat;
    }

    /**
     * 两个对象映射是否逐对象 canonical 相等（docs/01 §5 UP_TO_DATE 判定）。
     *
     * <p>键集不同即不等；同键比较
     * {@link CanonicalJson#canonicalizeToString(ObjectNode)}（对象键序与数值写法无关，
     * 缺失侧不与显式 null 相等）。
     *
     * @param left  对象 ID → 扁平 JSON
     * @param right 对象 ID → 扁平 JSON
     * @return true 表示两侧内容一致
     */
    static boolean canonEquals(Map<ObjectId, ObjectNode> left, Map<ObjectId, ObjectNode> right) {
        if (left.size() != right.size()) {
            return false;
        }
        for (Map.Entry<ObjectId, ObjectNode> entry : left.entrySet()) {
            ObjectNode other = right.get(entry.getKey());
            if (other == null
                    || !CanonicalJson.canonicalizeToString(entry.getValue())
                    .equals(CanonicalJson.canonicalizeToString(other))) {
                return false;
            }
        }
        return true;
    }
}
