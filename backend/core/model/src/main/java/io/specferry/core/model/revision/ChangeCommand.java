package io.specferry.core.model.revision;

import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 一次变更提交。{@code inputHash} 是请求的语义摘要，用于幂等重试的「同键异体」判定。
 *
 * @param projectId  项目
 * @param lineId     协作线
 * @param actorId    提交主体
 * @param idemKey    幂等键
 * @param expectedRev 客户端持有的最新 revision；与存储当前水位不一致即冲突
 * @param inputHash  请求语义摘要
 * @param ops        变更操作列表，不可变
 */
public record ChangeCommand(
        ObjectId projectId,
        ObjectId lineId,
        ObjectId actorId,
        UUID idemKey,
        long expectedRev,
        Sha256Digest inputHash,
        List<ChangeOp> ops) {

    public ChangeCommand {
        Objects.requireNonNull(projectId, "projectId must not be null");
        Objects.requireNonNull(lineId, "lineId must not be null");
        Objects.requireNonNull(actorId, "actorId must not be null");
        Objects.requireNonNull(idemKey, "idemKey must not be null");
        Objects.requireNonNull(inputHash, "inputHash must not be null");
        ops = List.copyOf(Objects.requireNonNull(ops, "ops must not be null"));
    }
}
