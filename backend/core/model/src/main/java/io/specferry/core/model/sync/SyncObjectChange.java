package io.specferry.core.model.sync;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.Sha256Digest;

import java.util.Objects;

/**
 * 计划差量中的单对象变更（docs/01 §5「预览」）。
 *
 * <p>{@code digest} 是该对象在冻结水位 R 处最新版本的完整摘要；{@code payload} 与存储落库同形——
 * 外层固定键（{@code irVersion/id/kind/parentId/orderKey}）与 payload 平铺在同一层（docs/01 §2），
 * 客户端可经 {@code IrObjectMapper.fromFlat} 直接还原。墓碑变更 {@code deleted=true} 且
 * {@code payload=null}，{@code digest} 为墓碑摘要。
 *
 * @param objectId 对象身份
 * @param kind     对象种类（取自投影，墓碑保留删除前的种类）
 * @param parentId 父目录 ID，根目录为 null
 * @param orderKey 同级排序键
 * @param deleted  是否为墓碑变更
 * @param digest   最新版本摘要（墓碑为 {@code ObjectDigest.tombstone()}）
 * @param payload  扁平形态的完整对象；墓碑为 null
 */
public record SyncObjectChange(
        ObjectId objectId,
        ObjectKind kind,
        ObjectId parentId,
        String orderKey,
        boolean deleted,
        Sha256Digest digest,
        ObjectNode payload) {

    public SyncObjectChange {
        Objects.requireNonNull(objectId, "objectId must not be null");
        Objects.requireNonNull(kind, "kind must not be null");
        Objects.requireNonNull(orderKey, "orderKey must not be null");
        Objects.requireNonNull(digest, "digest must not be null");
        if (deleted && payload != null) {
            throw new IllegalArgumentException("墓碑变更不得携带 payload: " + objectId.value());
        }
        if (!deleted && payload == null) {
            throw new IllegalArgumentException("活动变更必须携带 payload: " + objectId.value());
        }
    }

    /** 构造活动对象的差量项。 */
    public static SyncObjectChange of(
            ObjectId objectId, ObjectKind kind, ObjectId parentId, String orderKey,
            Sha256Digest digest, ObjectNode payload) {
        return new SyncObjectChange(objectId, kind, parentId, orderKey, false, digest, payload);
    }

    /** 构造墓碑差量项：payload 必为 null，digest 为墓碑摘要。 */
    public static SyncObjectChange tombstone(
            ObjectId objectId, ObjectKind kind, ObjectId parentId, String orderKey, Sha256Digest digest) {
        return new SyncObjectChange(objectId, kind, parentId, orderKey, true, digest, null);
    }
}
