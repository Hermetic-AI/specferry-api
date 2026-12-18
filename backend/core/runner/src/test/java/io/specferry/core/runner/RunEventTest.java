package io.specferry.core.runner;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunEventTest {

    private final UUID runId = UUID.randomUUID();

    @Test
    void payloadIsCopiedOnConstructionAndAccess() {
        byte[] source = "你".getBytes(StandardCharsets.UTF_8);
        RunEvent event = new RunEvent(runId, 1, 0, RunEventType.SSE_EVENT, RunChannel.RECEIVE, source);
        source[0] = 0;
        byte[] exposed = event.payload();
        exposed[0] = 0;

        assertThat(event.payload()).isEqualTo("你".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void equalityAndHashingFollowContent() {
        byte[] payload = {1, 2, 3};
        RunEvent first = new RunEvent(runId, 7, 10, RunEventType.WS_MESSAGE, RunChannel.RECEIVE, payload);
        RunEvent second = new RunEvent(runId, 7, 10, RunEventType.WS_MESSAGE, RunChannel.RECEIVE, payload.clone());

        assertThat(first).isEqualTo(second).hasSameHashCodeAs(second);
        assertThat(first).isNotEqualTo(new RunEvent(runId, 8, 10, RunEventType.WS_MESSAGE, RunChannel.RECEIVE, payload));
    }

    @Test
    void toStringDoesNotDumpPayload() {
        RunEvent event = new RunEvent(runId, 1, 0, RunEventType.BODY_CHUNK, RunChannel.RESPONSE,
                "secret-body".getBytes(StandardCharsets.UTF_8));

        assertThat(event.toString()).doesNotContain("secret-body").contains("11 bytes");
    }

    @Test
    void requiresIdentityAndPayload() {
        assertThatThrownBy(() -> new RunEvent(null, 1, 0, RunEventType.TERMINAL, RunChannel.RUN, new byte[0]))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new RunEvent(runId, 1, 0, RunEventType.TERMINAL, RunChannel.RUN, null))
                .isInstanceOf(NullPointerException.class);
    }
}
