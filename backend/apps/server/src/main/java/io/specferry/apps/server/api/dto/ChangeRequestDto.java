package io.specferry.apps.server.api.dto;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * 变更提交请求体（docs/01 §4「唯一写入口」）。
 *
 * @param expectedRev 客户端持有的最新 revision；与存储当前水位不一致即 409
 * @param changes     变更操作列表，按序应用
 */
public record ChangeRequestDto(
        @NotNull(message = "expectedRev 不能为空")
        @PositiveOrZero(message = "expectedRev 不能为负数")
        Long expectedRev,
        @NotEmpty(message = "changes 不能为空")
        @Valid
        List<ChangeItemDto> changes) {

    public ChangeRequestDto {
        // 保持 null 以便 @NotEmpty 由 Bean Validation 报告，而不是紧凑构造器里 NPE
        changes = changes == null ? null : List.copyOf(changes);
    }
}
