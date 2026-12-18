package io.specferry.core.runner;

import java.util.concurrent.Flow;

/**
 * 一次运行的句柄。签名来自 docs/02 §2。
 *
 * <p>本地运行状态为 {@code created → preparing → connecting → active → succeeded / failed / canceled / timed_out}，
 * 与远端 Task 状态分开。取消须关闭流、WS、定时器及所属子进程。
 */
public interface RunHandle extends AutoCloseable {

    /** 事件流。生产者从订阅后才开始发事件，序号单调，终态只能出现一次。 */
    Flow.Publisher<RunEvent> events();

    /** 接受控制命令：确认、取消、发送。 */
    void accept(RunCommand command);

    /** 取消运行并给出原因。 */
    void cancel(String reason);

    /** 释放句柄持有的全部资源。 */
    @Override
    void close();
}
