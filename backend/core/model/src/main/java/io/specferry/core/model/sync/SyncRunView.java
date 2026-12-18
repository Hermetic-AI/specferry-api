package io.specferry.core.model.sync;

import io.specferry.core.model.Sha256Digest;

import java.util.Objects;
import java.util.UUID;

/**
 * 同步 run 的读侧视图（docs/01 §5「apply 超时或客户端崩溃」）。
 *
 * <p>客户端崩溃恢复时按 {@code runId} 查询：PLANNED/DB_APPLIED 说明服务端尚未提交或已提交待确认，
 * 据此决定原样重试还是直接进入 ACK；ACKED 说明已确认，仅需重放确认结果；ABANDONED 表示 run 已被
 * 放弃，需重新 plan。
 *
 * @param runId       run 身份，同时是变更提交的幂等键
 * @param state       当前状态
 * @param expectedRev 受理时声明的水位（协议中的 R）
 * @param localHead   受理时客户端所在的本地 Git 提交
 * @param resultRev   提交结果 revision（V），未提交为 null
 * @param resultRoot  提交后的根摘要，未提交为 null
 * @param resultHead  ACK 确认的本地 Git 提交，未确认前为 null
 * @param error       失败原因，无失败为 null
 */
public record SyncRunView(
        UUID runId,
        SyncRunState state,
        long expectedRev,
        String localHead,
        Long resultRev,
        Sha256Digest resultRoot,
        String resultHead,
        String error, io.specferry.core.model.ObjectId bindingId) {

    public SyncRunView {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(state, "state must not be null");
        if (expectedRev < 0) {
            throw new IllegalArgumentException("expectedRev 不能为负数: " + expectedRev);
        }
    }
}
