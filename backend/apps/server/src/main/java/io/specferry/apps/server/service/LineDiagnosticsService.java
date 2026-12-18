package io.specferry.apps.server.service;

import io.specferry.apps.server.api.dto.ChangeResponse;
import io.specferry.apps.server.api.dto.LineDiagnosticsResponse;
import io.specferry.apps.server.api.dto.RepairDuplicateSettingsRequestDto;

/**
 * 协作线已有数据只读诊断与重复 SETTINGS 清理（09-B01/10-B01）。
 *
 * <p>诊断只读不写库；修复通过构造一次普通变更提交（删除除保留项外的全部活动 SETTINGS）
 * 委托 {@link ChangeService} 完成，因此写权限、字段权限、幂等、水位校验与审计均沿用唯一写入口。
 */
public interface LineDiagnosticsService {

    /**
     * 只读诊断协作线当前活动对象：重复 SETTINGS 与结构异常。
     *
     * @param projectId     项目 ID
     * @param lineId        协作线 ID
     * @param principalName 已认证主体名
     * @return 诊断结果；项目/线不存在返回明确 404/422
     */
    LineDiagnosticsResponse diagnose(String projectId, String lineId, String principalName);

    /**
     * 清理重复 SETTINGS：保留 {@code keepObjectId}，删除其余全部活动 SETTINGS，产生新 revision。
     *
     * @param projectId      项目 ID
     * @param lineId         协作线 ID
     * @param idempotencyKey 幂等键（UUID），沿用 {@link ChangeService} 幂等语义
     * @param request        保留对象与期望水位
     * @param principalName  已认证主体名
     * @return 变更响应（新 revision / 幂等重放）
     */
    ChangeResponse repairDuplicateSettings(String projectId, String lineId, String idempotencyKey,
            RepairDuplicateSettingsRequestDto request, String principalName);
}
