package io.specferry.core.runner;

/**
 * 事件通道：标明 payload 属于哪个方向或哪条附属流。
 */
public final class RunChannel {

    /** 发往目标的请求。 */
    public static final String REQUEST = "request";
    /** 来自目标的响应。 */
    public static final String RESPONSE = "response";
    /** 连接的上行消息。 */
    public static final String SEND = "send";
    /** 连接的下行消息。 */
    public static final String RECEIVE = "receive";
    /** 子进程或传输的标准错误输出。 */
    public static final String STDERR = "stderr";
    /** 运行自身的元数据（resolved、timing、assertion、terminal 等）。 */
    public static final String RUN = "run";

    private RunChannel() {
    }
}
