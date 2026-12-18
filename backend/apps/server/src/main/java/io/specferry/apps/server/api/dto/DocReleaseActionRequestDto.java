package io.specferry.apps.server.api.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * 人工重试/取消发布的请求体（P0-05 运维入口）。
 *
 * @param expectedSiteVersion 调用方持有的站点 lock_version（CAS 基准，并发冲突 409）
 */
public record DocReleaseActionRequestDto(
        @NotNull(message = "expectedSiteVersion 不能为空")
        @PositiveOrZero(message = "expectedSiteVersion 不能为负数")
        Long expectedSiteVersion) {
}
