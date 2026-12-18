package io.specferry.apps.server.api.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * 创建文档发布请求体（docs/03 §4.2）。
 *
 * @param projectId           项目 ID（规范形式的 UUID v4）
 * @param lineId              协作线 ID（规范形式的 UUID v4）
 * @param rev                 发布的固定 revision
 * @param expectedSiteVersion 调用方持有的站点 lock_version（CAS 基准，并发冲突 409）
 * @param expectedRootHash    可选的期望来源根摘要（64 位十六进制）；提供时须与目标 revision 真实根一致
 */
public record DocCreateReleaseRequestDto(
        @NotNull(message = "projectId 不能为空")
        String projectId,
        @NotNull(message = "lineId 不能为空")
        String lineId,
        @NotNull(message = "rev 不能为空")
        @PositiveOrZero(message = "rev 不能为负数")
        Long rev,
        @NotNull(message = "expectedSiteVersion 不能为空")
        @PositiveOrZero(message = "expectedSiteVersion 不能为负数")
        Long expectedSiteVersion,
        String expectedRootHash) {

    /** 兼容旧构造：不携带期望根摘要。 */
    public DocCreateReleaseRequestDto(String projectId, String lineId, Long rev, Long expectedSiteVersion) {
        this(projectId, lineId, rev, expectedSiteVersion, null);
    }
}
