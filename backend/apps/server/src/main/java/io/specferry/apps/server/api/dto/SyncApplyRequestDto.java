package io.specferry.apps.server.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

import java.util.List;

/**
 * 应用同步请求体（docs/01 §5「提交」）。
 *
 * <p>{@code resultRoot} 为客户端计算的预期根摘要，服务端独立计算并忽略该值——客户端以响应的
 * {@code rootHash} 自行比对。{@code changes} 允许为空列表（纯下行同步）。
 *
 * @param projectId   项目 ID（规范形式的 UUID v4）
 * @param lineId      协作线 ID（规范形式的 UUID v4）
 * @param runId       run 身份（UUID），同时作为变更提交的幂等键
 * @param baseRev     计划所依据的绑定基线 revision
 * @param expectedRev 计划冻结的远端水位 R，与存储当前水位做 CAS
 * @param planToken   plan 返回的防漂移令牌（64 位十六进制）
 * @param generation  客户端持有的绑定代次
 * @param localHead   客户端所在本地 Git 提交，可空
 * @param resultRoot  客户端计算的预期根摘要（仅作展示，服务端不信任）
 * @param changes     合并结果的变更操作，按序应用
 * @param conflicts   冲突处置登记，可空
 */
public record SyncApplyRequestDto(
        @NotBlank(message = "projectId 不能为空")
        String projectId,
        String bindingId,
        @NotBlank(message = "lineId 不能为空")
        String lineId,
        @NotBlank(message = "runId 不能为空")
        String runId,
        @NotNull(message = "baseRev 不能为空")
        @PositiveOrZero(message = "baseRev 不能为负数")
        Long baseRev,
        @NotNull(message = "expectedRev 不能为空")
        @PositiveOrZero(message = "expectedRev 不能为负数")
        Long expectedRev,
        @NotBlank(message = "planToken 不能为空")
        String planToken,
        @NotNull(message = "generation 不能为空")
        @PositiveOrZero(message = "generation 不能为负数")
        Long generation,
        String localHead,
        String resultRoot,
        @NotNull(message = "changes 不能为空")
        List<ChangeItemDto> changes,
        List<SyncConflictItemDto> conflicts) {

    public SyncApplyRequestDto {
        // 保持 null 以便 @NotNull 由 Bean Validation 报告，而不是紧凑构造器里 NPE
        changes = changes == null ? null : List.copyOf(changes);
        conflicts = conflicts == null ? null : List.copyOf(conflicts);
    }
}
