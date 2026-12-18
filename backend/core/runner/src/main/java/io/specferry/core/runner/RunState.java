package io.specferry.core.runner;

/**
 * 本地运行状态，与远端 Task 状态分开（docs/02 §2）。
 */
public enum RunState {
    CREATED,
    PREPARING,
    CONNECTING,
    ACTIVE,
    SUCCEEDED,
    FAILED,
    CANCELED,
    TIMED_OUT;

    /** 终态只能出现一次。 */
    public boolean isTerminal() {
        return this == SUCCEEDED || this == FAILED || this == CANCELED || this == TIMED_OUT;
    }
}
