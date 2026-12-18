package io.specferry.core.merge;

/**
 * 单处冲突：objectId 为对象级冲突的 ID（节点级合并时为 null），pointer 为 JSON Pointer。
 *
 * <p>冲突只记录、不抛异常，由调用方决定阻断提交或转人工解决（docs/01 §6「都阻断……允许恢复或
 * 复制为新对象」）。两种形态：
 *
 * <ul>
 *   <li><b>对象级冲突</b>（docs/01 §6 表格「删除对修改、同 ID 不同新增」）：整个对象无法收敛，
 *       {@code objectId} 为冲突对象 ID，{@code pointer} 为 {@code null}；</li>
 *   <li><b>Pointer 级冲突</b>（payload 内部下钻后仍无法收敛）：{@code objectId} 为所属对象 ID
 *       （{@link ThreeWayMerge#mergeNode(JsonNode, JsonNode, JsonNode, String)
 *       mergeNode} 未提供对象上下文时为 null），{@code pointer} 为 RFC 6901 JSON Pointer——
 *       根为空串 {@code ""}，键内 {@code ~} 写作 {@code ~0}、{@code /} 写作 {@code ~1}。</li>
 * </ul>
 *
 * @param objectId 冲突对象 ID 的字符串形式；无对象上下文时为 null
 * @param pointer  冲突位置；对象级冲突为 null，Pointer 级冲突非 null（根为空串）
 */
public record MergeConflict(String objectId, String pointer) {

    public MergeConflict {
        if (objectId == null && pointer == null) {
            throw new IllegalArgumentException("objectId 与 pointer 至少一项非空");
        }
    }
}
