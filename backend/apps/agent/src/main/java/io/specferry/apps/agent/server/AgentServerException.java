package io.specferry.apps.agent.server;

/**
 * Agent 与服务端交互失败的统一异常（docs/03 §1.1：3=授权或网络失败）。
 *
 * <p>三种类别：
 * <ul>
 *   <li>{@link Kind#AUTH}：登录凭据无效、限速、会话过期等授权类失败（HTTP 401/403/429）；</li>
 *   <li>{@link Kind#NETWORK}：无法建立连接、超时等网络类失败（服务端未给出 HTTP 状态）；</li>
 *   <li>{@link Kind#PROTOCOL}：服务端明确拒绝（404/409/422 等），{@link #code()} 原样转发
 *       响应体的稳定错误码（如 {@code BASE_EXPIRED}），不吞内部细节。</li>
 * </ul>
 *
 * <p>消息面向人，可直接打印给 CLI 用户；服务端原始错误码经 {@link #code()} 透传供程序分支。
 */
public class AgentServerException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 异常类别。 */
    public enum Kind {
        /** 授权类失败：凭据无效、限速、会话过期。 */
        AUTH,
        /** 网络类失败：连接失败、超时。 */
        NETWORK,
        /** 协议类失败：服务端明确拒绝（4xx/5xx），原始错误码经 {@link #code()} 透传。 */
        PROTOCOL
    }

    /** 服务端稳定错误码（如 {@code BASE_EXPIRED}）；AUTH 与 NETWORK 类为 {@code null}。 */
    private final Kind kind;

    /** 异常类别对应的原始 HTTP 状态码；NETWORK 类为 {@code null}。 */
    private final String code;

    private final Integer statusCode;

    /**
     * 构造异常。
     *
     * @param kind    类别
     * @param message 面向人的说明
     */
    public AgentServerException(Kind kind, String message) {
        this(kind, message, null, null, null);
    }

    /**
     * 构造带原因的异常（网络类常用）。
     *
     * @param kind    类别
     * @param message 面向人的说明
     * @param cause   底层 {@link java.io.IOException}
     */
    public AgentServerException(Kind kind, String message, Throwable cause) {
        this(kind, message, null, null, cause);
    }

    /**
     * 构造携带服务端错误码的异常（协议类常用）。
     *
     * @param kind       类别
     * @param message    面向人的说明
     * @param code       服务端稳定错误码，可 {@code null}
     * @param statusCode 原始 HTTP 状态码，可 {@code null}
     */
    public AgentServerException(Kind kind, String message, String code, Integer statusCode) {
        this(kind, message, code, statusCode, null);
    }

    /** 全参构造：包内可见（客户端与异常同包），供需要同时携带错误码与原因的场景使用。 */
    AgentServerException(Kind kind, String message, String code, Integer statusCode, Throwable cause) {
        super(message, cause);
        this.kind = java.util.Objects.requireNonNull(kind, "kind must not be null");
        this.code = code;
        this.statusCode = statusCode;
    }

    /** 异常类别。 */
    public Kind kind() {
        return kind;
    }

    /**
     * 服务端稳定错误码（响应体 {@code code} 字段原样转发，如 {@code BASE_EXPIRED}）；
     * AUTH 与 NETWORK 类为 {@code null}。
     */
    public String code() {
        return code;
    }

    /** 原始 HTTP 状态码；NETWORK 类为 {@code null}。 */
    public Integer statusCode() {
        return statusCode;
    }
}
