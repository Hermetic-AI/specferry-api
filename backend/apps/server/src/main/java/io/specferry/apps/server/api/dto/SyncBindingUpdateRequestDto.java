package io.specferry.apps.server.api.dto;

/**
 * 更新同步绑定请求体（PATCH /api/v1/sync/bindings/{bindingId}）。
 *
 * <p>{@code ref} 与 {@code subdir} 至少提供一项：{@code ref} 提供时不能为空白；{@code subdir}
 * 可显式传空串表示整个仓库，省略（null）时保持原值。基线、代次与禁用状态不接受客户端修改。
 *
 * @param ref    新 Git 引用（可空表示不改；提供时不能为空白）
 * @param subdir 仓库内子目录（可空表示不改；空串表示整个仓库）
 */
public record SyncBindingUpdateRequestDto(
        String ref,
        String subdir) {
}
