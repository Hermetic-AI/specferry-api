package io.specferry.apps.server.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * 清理重复 SETTINGS 的修复请求（10-B01）。
 *
 * <p>修复通过产生一个新 revision（删除除 {@code keepObjectId} 外的全部活动 SETTINGS）完成，
 * 历史版本可追溯；{@code expectedRev} 用于乐观并发校验，与当前水位不一致返回 409。
 *
 * @param keepObjectId 保留的 SETTINGS 对象 ID（规范 UUID v4）
 * @param expectedRev  客户端持有的当前水位
 */
public record RepairDuplicateSettingsRequestDto(
        @NotBlank(message = "keepObjectId 不能为空")
        String keepObjectId,
        @NotNull(message = "expectedRev 不能为空")
        @PositiveOrZero(message = "expectedRev 不能为负数")
        Long expectedRev) {
}
