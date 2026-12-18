package io.specferry.core.model.revision;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;

import java.util.Objects;

/**
 * 版本存储读出的对象现行版本：{@code object_head} 指向的最新活动版本（deleted=false）。
 *
 * <p>与 {@link io.specferry.core.model.IrObject} 的差异只有承载形态：本类型是存储读模型的
 * 扁平投影，{@code payload} 为该对象最新版本的纯 payload（不含 {@code irVersion/id/kind/
 * parentId/orderKey} 外层键）；构造 {@link io.specferry.core.model.IrObject} 时以
 * {@code IrObject.of(kind, id, parentId, orderKey, payload)} 还原。
 *
 * @param id       对象身份
 * @param kind     对象种类
 * @param parentId 父目录 ID，根目录为 null
 * @param orderKey 同级排序键
 * @param payload  该对象最新版本的纯 payload，不含外层五键
 */
public record StoredObject(ObjectId id, ObjectKind kind, ObjectId parentId, String orderKey, ObjectNode payload) {

    public StoredObject {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(kind, "kind must not be null");
        Objects.requireNonNull(orderKey, "orderKey must not be null");
        Objects.requireNonNull(payload, "payload must not be null");
    }
}
