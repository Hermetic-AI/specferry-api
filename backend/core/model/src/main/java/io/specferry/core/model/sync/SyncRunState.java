package io.specferry.core.model.sync;

/**
 * 同步 run 的生命周期状态（docs/01 §5）。每绑定至多一个待确认（PLANNED/DB_APPLIED）run。
 */
public enum SyncRunState {

    /** 已受理、尚未落库：仅存在于落库与提交之间的极短窗口（崩溃恢复重试的入口态）。 */
    PLANNED,
    /** 变更已提交（版本与投影可见），等待客户端本地生效后 ACK。 */
    DB_APPLIED,
    /** 客户端已确认：基线推进、代次递增，run 进入终态。 */
    ACKED,
    /** 失败终止（保留错误信息供查询）。 */
    FAILED,
    /** 已放弃：PLANNED/DB_APPLIED 的 run 被显式放弃，阻止后续 ACK（保留审计字段）。 */
    ABANDONED
}
