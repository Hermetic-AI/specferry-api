package io.specferry.core.runner;

/**
 * 事件类型。取值来自 docs/02 §2 的事件表。
 *
 * <p>HTTP 4xx 仍允许查看正文并执行断言。
 */
public final class RunEventType {

    /** 最终目标地址（掩码）与变量来源。 */
    public static final String RESOLVED = "resolved";
    /** DNS、连接、TLS、首字节、首个完整事件、总耗时；无法观测为空值。 */
    public static final String TIMING = "timing";
    /** 响应状态码与重复头。 */
    public static final String HEADERS = "headers";
    public static final String BODY_CHUNK = "body.chunk";
    public static final String SSE_EVENT = "sse.event";
    public static final String WS_MESSAGE = "ws.message";
    /** JSON-RPC 请求与响应（MCP、A2A）。 */
    public static final String RPC = "rpc";
    /** 远端 Task 状态更新。 */
    public static final String TASK_UPDATE = "task.update";
    public static final String ASSERTION = "assertion";
    public static final String WARNING = "warning";
    /** 终态：错误阶段、可重试性、结束原因。 */
    public static final String TERMINAL = "terminal";

    private RunEventType() {
    }
}
