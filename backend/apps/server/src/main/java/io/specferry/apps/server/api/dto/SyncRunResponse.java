package io.specferry.apps.server.api.dto;

/**
 * 同步 run 视图响应（docs/01 §5「恢复」）。客户端崩溃恢复按 {@code runId} 查询，
 * 据此决定原样重试、直接 ACK 还是重新 plan；{@code message} 给出下一步指引。
 *
 * @param runId       run 身份
 * @param state       生命周期状态：PLANNED / DB_APPLIED / ACKED / FAILED / ABANDONED
 * @param expectedRev 受理时声明的水位（协议中的 R）
 * @param localHead   受理时客户端所在的本地 Git 提交
 * @param resultRev   提交结果 revision（V），未提交为 null
 * @param resultRoot  提交后的根摘要（64 位十六进制），未提交为 null
 * @param resultHead  ACK 确认的本地 Git 提交，未确认前为 null
 * @param error       失败原因，无失败为 null
 * @param message     恢复指引（如 DB_APPLIED 直接 ACK），无指引为 null
 */
public record SyncRunResponse(
        String runId,
        String state,
        long expectedRev,
        String localHead,
        Long resultRev,
        String resultRoot,
        String resultHead,
        String error,
        String message, String bindingId) {

    public SyncRunResponse(String runId, String state, long expectedRev, String localHead,
            Long resultRev, String resultRoot, String resultHead, String error, String message) {
        this(runId, state, expectedRev, localHead, resultRev, resultRoot, resultHead, error, message, null);
    }

    /** 兼容旧 8 参构造：不携带恢复指引。 */
    public SyncRunResponse(String runId, String state, long expectedRev, String localHead,
            Long resultRev, String resultRoot, String resultHead, String error) {
        this(runId, state, expectedRev, localHead, resultRev, resultRoot, resultHead, error, null);
    }
}
