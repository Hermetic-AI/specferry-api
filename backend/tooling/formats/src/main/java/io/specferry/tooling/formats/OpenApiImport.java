package io.specferry.tooling.formats;

import io.specferry.core.model.IrObject;

import java.util.List;
import java.util.Objects;

/**
 * OpenAPI 文档导入结果：IR 对象集合、损失报告与统计。
 *
 * <p>对象 ID 由导入方生成的 UUID v4（{@code ObjectId.newId()}），同一文档两次导入得到的
 * ID 不同，但 {@code orderKey} 序列稳定。统计计数与 {@code objects} 一一对应，
 * {@code hasSettings} 在正常导入中恒为 true。
 *
 * @param objects        生成的 IR 对象，已按 orderKey 升序排列（settings → folders → operations → schemas）
 * @param losses         损失报告条目，warning 不阻断导入
 * @param folderCount    folder 对象数量（来自 operation 的 tags[0]）
 * @param operationCount operation 对象数量（来自 paths 的 8 个 HTTP 方法）
 * @param schemaCount    schema 对象数量（来自 components.schemas）
 * @param hasSettings    是否生成了单例 settings 对象
 */
public record OpenApiImport(
        List<IrObject> objects,
        List<ImportLoss> losses,
        int folderCount,
        int operationCount,
        int schemaCount,
        boolean hasSettings) {

    public OpenApiImport {
        Objects.requireNonNull(objects, "objects must not be null");
        Objects.requireNonNull(losses, "losses must not be null");
        objects = List.copyOf(objects);
        losses = List.copyOf(losses);
    }
}
