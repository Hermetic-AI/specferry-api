package io.specferry.apps.server.api.dto;

import java.util.List;

/**
 * 协作线只读诊断响应（09-B01/10-B01）。
 *
 * <p>只读不写库：报告当前活动对象中已有的重复 SETTINGS 与结构异常，不因现有非法数据抛错。
 *
 * @param projectId      项目 ID
 * @param lineId         协作线 ID
 * @param headRev        当前水位 revision
 * @param rootHash       当前水位根摘要（64 位十六进制）
 * @param healthy        是否无任何冲突
 * @param conflicts      冲突列表（重复 SETTINGS、结构异常）
 * @param repairEndpoint 存在重复 SETTINGS 时给出的修复端点路径；否则为 null
 * @param repairHint     存在重复 SETTINGS 时的修复提示；否则为 null
 */
public record LineDiagnosticsResponse(
        String projectId,
        String lineId,
        long headRev,
        String rootHash,
        boolean healthy,
        List<DuplicateSettingsConflict> conflicts,
        String repairEndpoint,
        String repairHint) {

    public LineDiagnosticsResponse {
        conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
    }
}
