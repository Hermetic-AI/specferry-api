package io.specferry.apps.server.api.dto;

import com.fasterxml.jackson.databind.JsonNode;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/**
 * 单个变更操作（docs/01 §4 唯一写入口）。
 *
 * <p>{@code op} 与字段的组合校验（upsert 必须带 {@code object}、delete 必须带 {@code id}）在 service 层完成，
 * 这里只做单字段格式约束。
 *
 * @param op       操作类型，只接受 {@code upsert} 或 {@code delete}
 * @param object   upsert 时的完整扁平 IR 对象（docs/01 §2：外层固定键与 payload 平铺在同一层）
 * @param id       delete 时的目标对象 ID（规范形式的 UUID v4）
 * @param ifDigest 可选乐观锁前置摘要（64 位十六进制），给定时与对象当前摘要不一致即冲突
 */
public record ChangeItemDto(
        @NotBlank(message = "op 不能为空")
        @Pattern(regexp = "upsert|delete", message = "op 只接受 upsert 或 delete")
        String op,
        JsonNode object,
        String id,
        String ifDigest) {

    /** 新增或整体覆盖一个对象。 */
    public static final String OP_UPSERT = "upsert";

    /** 删除一个对象（写墓碑）。 */
    public static final String OP_DELETE = "delete";
}
