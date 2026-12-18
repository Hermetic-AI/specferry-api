package io.specferry.core.model.revision;

import io.specferry.core.model.ObjectId;

/**
 * 版本写入冲突。原因码是稳定契约，API 层按它决定状态码；不携带任何内部细节。
 */
public class RevisionConflict extends RuntimeException {

    /** 冲突原因。 */
    public enum Reason {
        /** {@code expectedRev} 与当前水位不一致。 */
        EXPECTED_REV_MISMATCH,
        /** 对象当前摘要与前置 {@code ifDigest} 不一致。 */
        OBJECT_DIGEST_MISMATCH,
        /** 目标对象不存在（如删除未知对象）。 */
        OBJECT_NOT_FOUND,
        /** 幂等键已被同一主体用不同请求体使用。 */
        IDEM_KEY_CONFLICT,
    }

    private final Reason reason;
    private final ObjectId objectId;
    private final long currentRev;

    public RevisionConflict(Reason reason, ObjectId objectId, long currentRev) {
        super(reason.name());
        this.reason = reason;
        this.objectId = objectId;
        this.currentRev = currentRev;
    }

    public Reason reason() {
        return reason;
    }

    /** 冲突对象，水位冲突等场景为 null。 */
    public ObjectId objectId() {
        return objectId;
    }

    /** 冲突时的存储水位；与水位无关的冲突为 -1。 */
    public long currentRev() {
        return currentRev;
    }
}
