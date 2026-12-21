package io.specferry.apps.agent.sync;

/**
 * 一处待人工解决的合并冲突（docs/01 §6：删除对修改、双端同路径不同值等阻断场景）。
 *
 * @param objectId 冲突对象 ID
 * @param pointer  JSON Pointer
 * @param hint     面向人的说明（含基线/本地/远端摘要的指向）
 */
public record ConflictReport(String objectId, String pointer, String hint) {

    public ConflictReport {
        if (objectId == null || objectId.isBlank()) {
            throw new IllegalArgumentException("objectId 不能为空");
        }
        if (pointer == null) {
            pointer = "";
        }
    }
}
