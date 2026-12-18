package io.specferry.core.model.revision;

import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;

/**
 * 单个变更操作。{@code ifDigest} 为并发控制的可选前置条件：给定时不等于该对象当前摘要即冲突。
 */
public sealed interface ChangeOp {

    /**
     * 新增或整体覆盖一个对象。
     *
     * @param object   完整 IR 对象
     * @param ifDigest 乐观锁前置摘要，null 表示不校验
     */
    record Upsert(IrObject object, Sha256Digest ifDigest) implements ChangeOp {
    }

    /**
     * 删除一个对象（写墓碑）。
     *
     * @param objectId 目标对象 ID
     * @param ifDigest 乐观锁前置摘要，null 表示不校验
     */
    record Delete(ObjectId objectId, Sha256Digest ifDigest) implements ChangeOp {
    }
}
