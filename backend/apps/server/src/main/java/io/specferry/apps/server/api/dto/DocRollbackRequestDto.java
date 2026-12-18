package io.specferry.apps.server.api.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * 站点回滚请求体（docs/03 §4.2：只允许回滚到 READY 状态的发布）。
 *
 * @param releaseId           目标发布 ID（规范形式的 UUID v4）
 * @param expectedSiteVersion 调用方持有的站点 lock_version（CAS 基准，并发冲突 409）
 */
public record DocRollbackRequestDto(
        @NotNull(message = "releaseId 不能为空")
        String releaseId,
        @NotNull(message = "expectedSiteVersion 不能为空")
        @PositiveOrZero(message = "expectedSiteVersion 不能为负数")
        Long expectedSiteVersion) {
}
