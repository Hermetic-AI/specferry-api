package io.specferry.core.model.sync;

/**
 * 同步基线冲突：代次、防漂移令牌或基线与绑定当前状态不符（docs/01 §5「基线过期」）。
 *
 * <p>刻意不复用 {@code RevisionConflict}——那是版本写入的水位/摘要冲突，语义不同；本异常由
 * {@code SyncStore} 抛出，API 层统一映射为 409 {@code BASE_EXPIRED}，客户端须重新 plan。
 *
 * <p>原因码是稳定契约，只含 {@link Reason#BASE_EXPIRED}：generation、planToken 与基线不符
 * 都归入它，不向调用方区分内部细节。
 */
public class SyncConflictException extends RuntimeException {

    /** 冲突原因。 */
    public enum Reason {
        /** 绑定代次、计划令牌或基线与绑定当前状态不一致，需重新 plan 建立新基线。 */
        BASE_EXPIRED
    }

    private final Reason reason;

    public SyncConflictException(Reason reason, String detail) {
        super(detail);
        this.reason = reason;
    }

    /** 冲突原因。 */
    public Reason reason() {
        return reason;
    }
}
