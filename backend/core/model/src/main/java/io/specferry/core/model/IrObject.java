package io.specferry.core.model;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Objects;

/**
 * IR 对象外层。每个对象固定 {@code irVersion/id/kind/parentId/orderKey}，根目录 parentId 为 null（docs/01 §2）。
 *
 * <p>{@code payload} 承载该种类的其余字段（contract、manual、execution 等），结构按 kind 区分，
 * 具体字段校验与规范化在后续工单中实现；本类型只保证外层约束。Jackson 节点本身可变，构造后请勿再改写。
 *
 * @param irVersion IR 主版本，当前只接受 {@link IrVersion#CURRENT}
 * @param id        对象身份，移动与改名后保持不变
 * @param kind      对象种类
 * @param parentId  父目录 ID，根目录为 null
 * @param orderKey  同级排序键
 * @param payload   该种类的其余字段
 */
public record IrObject(
        int irVersion,
        ObjectId id,
        ObjectKind kind,
        ObjectId parentId,
        String orderKey,
        ObjectNode payload) {

    public IrObject {
        if (!IrVersion.isKnown(irVersion)) {
            throw new IllegalArgumentException("不支持的 irVersion: " + irVersion + "，当前只读写 " + IrVersion.CURRENT);
        }
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(kind, "kind must not be null");
        Objects.requireNonNull(orderKey, "orderKey must not be null");
        Objects.requireNonNull(payload, "payload must not be null");
    }

    /** 以当前 IR 版本构造对象。 */
    public static IrObject of(
            ObjectKind kind, ObjectId id, ObjectId parentId, String orderKey, ObjectNode payload) {
        return new IrObject(IrVersion.CURRENT, id, kind, parentId, orderKey, payload);
    }

    /** 是否为根对象（无父目录）。 */
    public boolean isRoot() {
        return parentId == null;
    }
}
