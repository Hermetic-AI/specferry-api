package io.specferry.apps.server.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

import java.util.List;

/**
 * 冲突处置登记项（docs/01 §5「合并」）。冲突正文默认留在本机，服务端只登记摘要与结论。
 *
 * @param objectId     冲突对象 ID
 * @param pointer      对象内的 JSON Pointer，对象级冲突可空（落空串）
 * @param baseDigest   基线侧摘要（64 位十六进制），缺失可空
 * @param localDigest  本地侧摘要（64 位十六进制），缺失可空
 * @param remoteDigest 远端侧摘要（64 位十六进制），缺失可空
 * @param resolution   处置结论：{@code kept_local} / {@code kept_remote} / {@code manual}
 * @param resolver     处置人标识，机器裁决可空
 */
public record SyncConflictItemDto(
        @NotBlank(message = "objectId 不能为空")
        String objectId,
        String pointer,
        String baseDigest,
        String localDigest,
        String remoteDigest,
        @NotBlank(message = "resolution 不能为空")
        String resolution,
        String resolver) {
}
