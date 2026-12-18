package io.specferry.testkit;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 守护固定夹具的字节完整性。
 *
 * <p>{@code whatwg-delta-id-7.sse} 是 docs/02 §2.2 的固定测试输入，期望结果：一条 {@code delta} 事件，
 * id 为 7，正文两行（"你\n好"），心跳不计业务帧。SSE 解析器必须把它按每个字节断开来测，
 * 因此文件不能含 CR，也不能被行尾转换改写。
 */
class SseFixtureTest {

    private static final String FIXTURE = "/testkit/sse/whatwg-delta-id-7.sse";

    private static final String EXPECTED = ": keepalive\nid: 7\nevent: delta\ndata: 你\ndata: 好\n\n";

    @Test
    void fixtureIsByteExact() throws IOException {
        byte[] bytes;
        try (InputStream in = SseFixtureTest.class.getResourceAsStream(FIXTURE)) {
            assertThat(in).as("缺少夹具 %s", FIXTURE).isNotNull();
            bytes = in.readAllBytes();
        }

        assertThat(bytes).as("夹具共 52 字节").hasSize(52);
        assertThat(new String(bytes, StandardCharsets.UTF_8)).isEqualTo(EXPECTED);
        for (byte b : bytes) {
            assertThat(b).as("夹具不得含 CR").isNotEqualTo((byte) '\r');
        }
    }
}
