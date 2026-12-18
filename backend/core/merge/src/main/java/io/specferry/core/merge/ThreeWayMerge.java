package io.specferry.core.merge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.CanonicalJson;
import io.specferry.core.model.ObjectId;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * 三方合并引擎（docs/01 §6「合并规则与验收」）：对基线 B、本地 L、远端 R 做确定性合并。
 *
 * <p><b>节点级规则</b>（按 JSON Pointer 递归，逐条对应 docs/01 §6 首段）：
 *
 * <ol>
 *   <li>{@code L=B → R}：本地未变取远端（远端缺失即远端删除生效）；</li>
 *   <li>{@code R=B → L}：远端未变取本地（本地缺失即本地删除生效）；</li>
 *   <li>{@code L=R → L}：双端改到同一值，收敛取公共值，不算冲突；</li>
 *   <li>三方两两不同：三方都是对象则继续按键下钻；数组无稳定 ID 一律整段冲突（双方改顺序
 *       成环只能人工解决，docs/01 §6 表格；按子项 ID 合并属扫描器所有权规则，docs/01 §6
 *       引 docs/03，在进入本引擎前完成）；标量、或任一侧类型改变，判冲突。</li>
 * </ol>
 *
 * <p><b>三种状态</b>（docs/01 §6「缺失、显式 null、空串分开表示」）：一侧「缺失」用 null 引用
 * 表示，「显式 null」是 {@code NullNode}，「空串」是 {@code TextNode("")}，三者互不相等——
 * null 与空串都是值而非缺失；删除语义只由「缺失」表达，因此一侧删除、另一侧修改时按规则走到
 * 冲突（删除对修改阻断），双侧都缺失则保持缺失，一侧置 null、另一侧修改时因 null 是值而冲突。
 *
 * <p><b>相等判定</b>统一用 {@link CanonicalJson#canonicalizeToString(JsonNode)}：对象键序与数值
 * 写法（{@code 1} 与 {@code 1.0}）无关。输入含无法规范化的节点（NaN/Infinity、超 2^53 整数、
 * 未配对代理项）时按 {@link CanonicalJson} 约定抛出 {@link IllegalArgumentException}——这类值
 * 无法参与摘要（docs/01 §2「超出安全数值精度的输入存原始词法与类型标签」），不属于可合并范围。
 *
 * <p><b>冲突处理</b>（docs/01 §6 表格「删除对修改、同 ID 不同新增、移动到不同父级都阻断」）：
 * 冲突从不抛异常，全部收集进 {@link MergeResult#conflicts()}；冲突处的合并结果保留基线值
 * （基线缺失则该处缺席），供调用方展示基线/本地/远端与最终预览，要求选边或编辑。是否阻断提交、
 * 何时写墓碑由调用方依据 {@link MergeResult} 的约定判定。
 */
public final class ThreeWayMerge {

    /** JSON Pointer 根指针（RFC 6901）。 */
    private static final String ROOT_POINTER = "";

    /** JSON Pointer 层级分隔符。 */
    private static final String POINTER_SEPARATOR = "/";

    /** JSON Pointer 键内转义对：{@code ~} → {@code ~0}（RFC 6901 §4）。 */
    private static final String TILDE = "~";
    private static final String TILDE_ESCAPED = "~0";

    /** JSON Pointer 键内转义对：{@code /} → {@code ~1}（RFC 6901 §4）。 */
    private static final String SLASH = "/";
    private static final String SLASH_ESCAPED = "~1";

    private ThreeWayMerge() {
    }

    /**
     * 对象集合级合并：对 B∪L∪R 中每个 id 做 payload 三方合并；某侧缺失视为「无此对象」，
     * 删除语义按 docs/01 §6（缺失与显式 null 分开）。
     *
     * <p>逐条规则（docs/01 §6 表格）：
     *
     * <ul>
     *   <li><b>三方都在</b>：payload 走与 {@link #mergeNode(JsonNode, JsonNode, JsonNode, String)
     *       mergeNode} 相同的 Pointer 递归；</li>
     *   <li><b>仅 base 有</b>：缺失的一侧是删除意图——另一侧与 base 相等则删除生效，合并结果中
     *       该对象<b>缺席</b>（墓碑由调用方依 {@link MergeResult} 约定判定）；另一侧已修改则
     *       「删除对修改」阻断，记对象级冲突 {@code MergeConflict(objectId, null)}，merged 中
     *       保留基线对象供预览；两侧都缺失即双端同删，缺席且无冲突；</li>
     *   <li><b>base 与另一侧都无而一侧有</b>：新增，原样进入 merged；双端都新增且值规范相等则
     *       收敛为一份，双端新增不同值即「同 ID 不同新增」阻断，记对象级冲突；因基线缺失，
     *       该对象在 merged 中缺席，由调用方人工选边或复制为新对象；</li>
     *   <li><b>跨对象互不影响</b>：一个对象的冲突不阻断其他对象的合并。</li>
     * </ul>
     *
     * @param base   基线对象集合（键为对象 ID，值为 payload）
     * @param local  本地工作树对象集合
     * @param remote 平台协作线对象集合
     * @return 合并结果；merged 与 conflicts 为不可变快照，元素与输入节点无共享（深拷贝）
     */
    public static MergeResult mergeObjects(
            Map<ObjectId, ObjectNode> base,
            Map<ObjectId, ObjectNode> local,
            Map<ObjectId, ObjectNode> remote) {
        Objects.requireNonNull(base, "base must not be null");
        Objects.requireNonNull(local, "local must not be null");
        Objects.requireNonNull(remote, "remote must not be null");

        List<MergeConflict> conflicts = new ArrayList<>();
        Map<ObjectId, ObjectNode> merged = new LinkedHashMap<>();
        // 按 ID 字符串序处理，保证冲突收集顺序与 merged 迭代顺序确定
        Set<ObjectId> allIds = new TreeSet<>(Comparator.comparing(ObjectId::value));
        allIds.addAll(base.keySet());
        allIds.addAll(local.keySet());
        allIds.addAll(remote.keySet());
        for (ObjectId id : allIds) {
            mergeOneObject(base.get(id), local.get(id), remote.get(id), id, merged, conflicts);
        }
        return new MergeResult(merged, conflicts);
    }

    /**
     * 单对象 payload 的 JSON Pointer 递归三方合并（L=B→R；R=B→L；L=R→L；否则下钻或冲突）。
     *
     * <p>「缺失」（null 引用）、「显式 null」（NullNode）、「空串」按类 Javadoc 所述三态分开；
     * 相等判定用 {@link CanonicalJson#canonicalizeToString(JsonNode)}。冲突处的合并结果保留
     * 基线值（基线缺失则缺席），冲突 Pointer 逐条记录进 {@link MergeResult#conflicts()}，
     * 根冲突的 pointer 为空串 {@code ""}。
     *
     * @param base     基线节点，缺失传 null
     * @param local    本地节点，缺失传 null
     * @param remote   远端节点，缺失传 null
     * @param objectId 所属对象 ID 的字符串形式，可空：非空且为规范 UUID v4 时，merged 以
     *                 {@link ObjectId} 为键收录合并后的 payload；根级删除/缺失或 objectId 非规范
     *                 UUID 时 merged 缺席；冲突记录原样携带该字符串（可为 null）
     * @return 合并结果；merged 与 conflicts 为不可变快照，元素与输入节点无共享（深拷贝）
     */
    public static MergeResult mergeNode(
            JsonNode base,
            JsonNode local,
            JsonNode remote,
            String objectId) {
        List<MergeConflict> conflicts = new ArrayList<>();
        JsonNode mergedNode = mergeRecursively(base, local, remote, objectId, ROOT_POINTER, conflicts);

        Map<ObjectId, ObjectNode> merged = new LinkedHashMap<>();
        // MergeResult 以 ObjectId 为键：仅规范 UUID v4 能成为键，其余形式只进冲突记录
        if (objectId != null && mergedNode != null && mergedNode.isObject()
                && ObjectId.isCanonical(objectId)) {
            merged.put(new ObjectId(objectId), (ObjectNode) mergedNode);
        }
        return new MergeResult(merged, conflicts);
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    /** 集合级单对象分派：按「缺失侧=删除意图」的集合语义分派到递归合并。 */
    private static void mergeOneObject(
            ObjectNode basePayload,
            ObjectNode localPayload,
            ObjectNode remotePayload,
            ObjectId id,
            Map<ObjectId, ObjectNode> merged,
            List<MergeConflict> conflicts) {
        if (localPayload == null && remotePayload == null) {
            // 双端都无此对象：双端同删（或本就不存在）→ 缺席，无冲突
            return;
        }
        if (basePayload == null) {
            if (localPayload == null) {
                merged.put(id, remotePayload.deepCopy());
            } else if (remotePayload == null) {
                merged.put(id, localPayload.deepCopy());
            } else if (canonEquals(localPayload, remotePayload)) {
                merged.put(id, localPayload.deepCopy());
            } else {
                // 同 ID 不同新增：阻断（docs/01 §6）；基线缺失 → merged 缺席，人工选边
                conflicts.add(new MergeConflict(id.value(), null));
            }
            return;
        }
        if (localPayload == null || remotePayload == null) {
            JsonNode survivor = localPayload == null ? remotePayload : localPayload;
            if (canonEquals(survivor, basePayload)) {
                // 删除对未变：删除意图生效 → 缺席，墓碑由调用方写（docs/01 §6「删除对未变写墓碑」）
                return;
            }
            // 删除对修改：阻断（docs/01 §6）；merged 保留基线对象供预览
            conflicts.add(new MergeConflict(id.value(), null));
            merged.put(id, basePayload.deepCopy());
            return;
        }
        // 三方都在：payload 走 Pointer 级递归
        JsonNode payload = mergeRecursively(basePayload, localPayload, remotePayload,
                id.value(), ROOT_POINTER, conflicts);
        if (payload instanceof ObjectNode mergedPayload) {
            merged.put(id, mergedPayload);
        }
    }

    /**
     * Pointer 级递归合并核心。返回合并后的节点；返回 null 表示「该处应以缺失（删除/缺席）生效」。
     * 所有返回节点均为新建或深拷贝，与输入树无共享。
     */
    private static JsonNode mergeRecursively(
            JsonNode base,
            JsonNode local,
            JsonNode remote,
            String objectId,
            String pointer,
            List<MergeConflict> conflicts) {
        // L=B → R（含双端缺失收敛为缺失）
        if (canonEquals(local, base)) {
            return copyOf(remote);
        }
        // R=B → L
        if (canonEquals(remote, base)) {
            return copyOf(local);
        }
        // L=R → L：双端同改收敛，不算冲突
        if (canonEquals(local, remote)) {
            return copyOf(local);
        }
        // 三方两两不同：三方都是对象才继续下钻；数组整段冲突、标量/类型改变冲突
        if (base instanceof ObjectNode baseObject
                && local instanceof ObjectNode localObject
                && remote instanceof ObjectNode remoteObject) {
            return mergeObjectFields(baseObject, localObject, remoteObject, objectId, pointer, conflicts);
        }
        conflicts.add(new MergeConflict(objectId, pointer));
        // 冲突处保留基线值供预览；基线缺失（如双端同位新增不同值）则缺席
        return copyOf(base);
    }

    /** 对象按键下钻：对 B∪L∪R 的每个键递归，删除/缺席的键不写入结果。 */
    private static JsonNode mergeObjectFields(
            ObjectNode base,
            ObjectNode local,
            ObjectNode remote,
            String objectId,
            String pointer,
            List<MergeConflict> conflicts) {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        // 键按字符串序处理，保证 merged 的键序确定（规范化本身与键序无关）
        Set<String> keys = new TreeSet<>();
        base.fieldNames().forEachRemaining(keys::add);
        local.fieldNames().forEachRemaining(keys::add);
        remote.fieldNames().forEachRemaining(keys::add);
        for (String key : keys) {
            JsonNode mergedChild = mergeRecursively(base.get(key), local.get(key), remote.get(key),
                    objectId, childPointer(pointer, key), conflicts);
            if (mergedChild != null) {
                result.set(key, mergedChild);
            }
        }
        return result;
    }

    /** 规范化相等判定：缺失（null）只与缺失相等，与显式 null 不相等。 */
    private static boolean canonEquals(JsonNode left, JsonNode right) {
        if (left == null && right == null) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        return CanonicalJson.canonicalizeToString(left).equals(CanonicalJson.canonicalizeToString(right));
    }

    /** RFC 6901 子指针：父指针 + 分隔符 + 转义后的键。 */
    private static String childPointer(String pointer, String key) {
        return pointer + POINTER_SEPARATOR + escapePointerToken(key);
    }

    /** RFC 6901 §4：先转义 {@code ~} 为 {@code ~0}，再转义 {@code /} 为 {@code ~1}。 */
    private static String escapePointerToken(String token) {
        return token.replace(TILDE, TILDE_ESCAPED).replace(SLASH, SLASH_ESCAPED);
    }

    /** 深拷贝：null（缺失）原样返回，其余节点与输入树断开共享。 */
    private static JsonNode copyOf(JsonNode node) {
        return node == null ? null : node.deepCopy();
    }
}
