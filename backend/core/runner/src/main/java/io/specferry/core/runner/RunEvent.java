package io.specferry.core.runner;

import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/**
 * 运行事件。{@code runId + seq} 标识一帧，未确认块最多 32 个或 4 MiB，以较小者为准（docs/02 §1.2）。
 *
 * <p>写入历史前须复制并脱敏 payload。本类型不可变：构造与读取都复制数组。
 *
 * @param runId        运行 ID
 * @param seq          序号，单次运行内单调递增
 * @param elapsedNanos 自运行开始的纳秒数
 * @param type         事件类型，取值见 {@link RunEventType}
 * @param channel      通道，取值见 {@link RunChannel}
 * @param payload      原始字节
 */
public record RunEvent(UUID runId, long seq, long elapsedNanos, String type, String channel, byte[] payload) {

    public RunEvent {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(channel, "channel must not be null");
        payload = Objects.requireNonNull(payload, "payload must not be null").clone();
    }

    @Override
    public byte[] payload() {
        return payload.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof RunEvent other
                && runId.equals(other.runId) && seq == other.seq && elapsedNanos == other.elapsedNanos
                && type.equals(other.type) && channel.equals(other.channel) && Arrays.equals(payload, other.payload);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(runId, seq, elapsedNanos, type, channel);
        return 31 * result + Arrays.hashCode(payload);
    }

    @Override
    public String toString() {
        return "RunEvent[runId=" + runId + ", seq=" + seq + ", elapsedNanos=" + elapsedNanos
                + ", type=" + type + ", channel=" + channel + ", payload=" + payload.length + " bytes]";
    }
}
