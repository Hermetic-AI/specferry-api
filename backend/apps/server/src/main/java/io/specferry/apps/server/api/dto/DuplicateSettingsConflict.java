package io.specferry.apps.server.api.dto;

import java.util.List;

/**
 * 协作线只读诊断中的一条冲突项（09-B01/10-B01）。
 *
 * <p>当前主要用于 {@code DUPLICATE_SETTINGS}：已有重复 SETTINGS 对象时列出全部候选与建议保留项；
 * 结构冲突（操作缺少 method/path、parentId 悬空/非目录、父子成环）也复用本结构，此时
 * {@code candidates} 为空、{@code objectId} 指向问题对象。
 *
 * @param type       稳定冲突类型，如 DUPLICATE_SETTINGS / OPERATION_MISSING_METHOD / PARENT_NOT_FOUND
 * @param message    面向人的说明
 * @param objectId   结构冲突关联的对象 ID；DUPLICATE_SETTINGS 为 null
 * @param candidates 重复 SETTINGS 的候选列表；非重复类冲突为空列表
 */
public record DuplicateSettingsConflict(
        String type,
        String message,
        String objectId,
        List<Candidate> candidates) {

    public static final String TYPE_DUPLICATE_SETTINGS = "DUPLICATE_SETTINGS";

    public DuplicateSettingsConflict {
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
    }

    /** 重复 SETTINGS 冲突。 */
    public static DuplicateSettingsConflict duplicateSettings(String message, List<Candidate> candidates) {
        return new DuplicateSettingsConflict(TYPE_DUPLICATE_SETTINGS, message, null, candidates);
    }

    /** 结构类冲突（只定位到单个对象）。 */
    public static DuplicateSettingsConflict structural(String type, String message, String objectId) {
        return new DuplicateSettingsConflict(type, message, objectId, List.of());
    }

    /**
     * 重复 SETTINGS 候选。
     *
     * @param objectId       对象 ID
     * @param rev            从 {@code object_head.rev} 读取的当前对象最后变更 revision；查不到为 null
     * @param title          标题摘要（优先 payload 的 title/name，其次 manual.summary）
     * @param recommendedKeep 是否按确定性规则建议保留
     */
    public record Candidate(String objectId, Long rev, String title, boolean recommendedKeep) {
    }
}
