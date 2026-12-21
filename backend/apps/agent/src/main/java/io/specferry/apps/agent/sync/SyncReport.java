package io.specferry.apps.agent.sync;

import java.util.List;

/**
 * 一次同步的执行报告。
 *
 * @param outcome    结论
 * @param remoteRev  远端水位 R
 * @param appliedRev 实际生效（或重放）的服务端 revision；未提交为 -1
 * @param localHead  本地 Git HEAD（工作区无仓库时为 null）
 * @param messages   面向人的过程说明（已脱敏）
 * @param conflicts  待人工解决的冲突清单，仅在 CONFLICTS 时非空
 */
public record SyncReport(
        Outcome outcome,
        long remoteRev,
        long appliedRev,
        String localHead,
        List<String> messages,
        List<ConflictReport> conflicts) {

    private static final long NOT_APPLIED = -1;

    public SyncReport {
        messages = messages == null ? List.of() : List.copyOf(messages);
        conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
        if (appliedRev < NOT_APPLIED) {
            throw new IllegalArgumentException("appliedRev 非法: " + appliedRev);
        }
    }

    public static SyncReport upToDate(long remoteRev, List<String> messages) {
        return new SyncReport(Outcome.UP_TO_DATE, remoteRev, NOT_APPLIED, null, messages, List.of());
    }
}
