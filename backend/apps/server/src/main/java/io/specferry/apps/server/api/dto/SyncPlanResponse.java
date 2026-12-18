package io.specferry.apps.server.api.dto;

import java.util.List;

/**
 * 同步计划响应（docs/01 §5「预览」）。差量固定在冻结的 {@code remoteRev} 上，
 * {@code planToken} 在 apply 时原样回传做防漂移校验。
 *
 * @param planToken  防漂移令牌（64 位十六进制）
 * @param baseRev    计划所依据的绑定基线 revision（B）
 * @param baseRoot   基线根摘要（64 位十六进制）
 * @param remoteRev  冻结的远端水位（R）
 * @param remoteRoot 冻结水位的根摘要（64 位十六进制）
 * @param generation 计划时的绑定代次
 * @param changes    B→R 差量；B=0 时为全量导出；无差异时为空列表
 */
public record SyncPlanResponse(
        String bindingId,
        String planToken,
        long baseRev,
        String baseRoot,
        long remoteRev,
        String remoteRoot,
        long generation,
        List<SyncPlanChangeDto> changes) {
}
