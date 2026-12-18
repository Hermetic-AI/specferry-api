package io.specferry.apps.server.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * 确认同步 run 请求体（docs/01 §5「本地生效」）。
 *
 * @param projectId  项目 ID（规范形式的 UUID v4）
 * @param lineId     协作线 ID（规范形式的 UUID v4）
 * @param runId      已提交（DB_APPLIED）的 run 身份（UUID）
 * @param resultHead 客户端本地生效的 Git 提交，可空
 * @param rev        待确认的结果 revision
 * @param rootHash   待确认的结果根摘要（64 位十六进制）
 */
public record SyncAckRequestDto(
        @NotBlank(message = "projectId 不能为空")
        String projectId,
        String bindingId,
        @NotBlank(message = "lineId 不能为空")
        String lineId,
        @NotBlank(message = "runId 不能为空")
        String runId,
        String resultHead,
        @NotNull(message = "rev 不能为空")
        @PositiveOrZero(message = "rev 不能为负数")
        Long rev,
        @NotBlank(message = "rootHash 不能为空")
        String rootHash) {
}
