package io.specferry.core.runner;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunPlanTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void defaultLimitsMatchDocumentedBudget() {
        // docs/02 §1.2 与 §2.2 给出的数值
        RunLimits limits = RunLimits.defaults();

        assertThat(limits.maxUnackedBlocks()).isEqualTo(32);
        assertThat(limits.maxUnackedBytes()).isEqualTo(4L * 1024 * 1024);
        assertThat(limits.slowConsumerTimeout()).isEqualTo(Duration.ofSeconds(15));
        assertThat(limits.connectTimeout()).isEqualTo(Duration.ofSeconds(10));
        assertThat(limits.requestTimeout()).isEqualTo(Duration.ofSeconds(60));
        assertThat(limits.previewMaxBytes()).isEqualTo(2L * 1024 * 1024);
        assertThat(limits.frameFlushInterval()).isEqualTo(Duration.ofMillis(50));
        assertThat(limits.ringMaxFrames()).isEqualTo(2_000);
        assertThat(limits.ringMaxBytes()).isEqualTo(16L * 1024 * 1024);
    }

    @Test
    void planFallsBackToDefaultLimits() {
        RunPlan plan = new RunPlan(UUID.randomUUID(), ObjectId.newId(), 3,
                mapper.createObjectNode(), mapper.createObjectNode(), null);

        assertThat(plan.limits()).isEqualTo(RunLimits.defaults());
        assertThatThrownBy(() -> new RunPlan(null, ObjectId.newId(), 1,
                mapper.createObjectNode(), mapper.createObjectNode(), null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void terminalStatesAreExactlyTheFourOutcomes() {
        assertThat(RunState.CREATED.isTerminal()).isFalse();
        assertThat(RunState.ACTIVE.isTerminal()).isFalse();

        assertThat(RunState.values()).filteredOn(RunState::isTerminal)
                .containsExactly(RunState.SUCCEEDED, RunState.FAILED, RunState.CANCELED, RunState.TIMED_OUT);
    }

    @Test
    void portsExposeFrozenClockAndCancellation() {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        ExecutionPorts ports = new ExecutionPorts() {
            @Override
            public Clock clock() {
                return Clock.systemUTC();
            }

            @Override
            public BooleanSupplier cancellation() {
                return cancelled::get;
            }
        };

        assertThat(ports.cancellation().getAsBoolean()).isFalse();
        cancelled.set(true);
        assertThat(ports.cancellation().getAsBoolean()).isTrue();
    }

    @Test
    void commandsRejectInvalidInput() {
        assertThat(new RunCommand.Send(new byte[] {9}, true).payload()).containsExactly(9);
        assertThatThrownBy(() -> new RunCommand.Ack(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RunCommand.Cancel(null)).isInstanceOf(NullPointerException.class);
    }
}
