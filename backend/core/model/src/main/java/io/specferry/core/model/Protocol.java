package io.specferry.core.model;

import java.util.Arrays;
import java.util.Locale;

/**
 * 接口的协议判别字段（docs/01 §2）。
 *
 * <p>SSE 复用 HTTP 握手并加 decoder；WS 增加 subprotocols 与消息样例；MCP、A2A 为 P2。未知协议按只读处理。
 */
public enum Protocol {

    HTTP,
    SSE,
    WS,
    MCP,
    A2A;

    /** 与文件格式一致的编码。 */
    public String code() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static Protocol fromCode(String code) {
        return Arrays.stream(values())
                .filter(protocol -> protocol.code().equals(code))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未知的协议: " + code));
    }
}
