package io.specferry.core.runner;

import java.util.Objects;

/**
 * 控制命令。Bridge 只暴露 capabilities、run.start、run.ack、run.cancel、ws.send 与受控协议交互；
 * Git、读任意文件、执行任意程序不在命令集内（docs/02 §1.2）。
 */
public sealed interface RunCommand {

    /** 确认已收到截至 {@code uptoSeq}（含）的事件，释放未确认窗口。 */
    record Ack(long uptoSeq) implements RunCommand {
        public Ack {
            if (uptoSeq < 0) {
                throw new IllegalArgumentException("uptoSeq 不能为负: " + uptoSeq);
            }
        }
    }

    /** 取消运行。取消立即终止读取，只运行清理钩子。 */
    record Cancel(String reason) implements RunCommand {
        public Cancel {
            Objects.requireNonNull(reason, "reason must not be null");
        }
    }

    /** 在已建立的连接上发送一帧。 */
    record Send(byte[] payload, boolean text) implements RunCommand {
        public Send {
            payload = Objects.requireNonNull(payload, "payload must not be null").clone();
        }

        @Override
        public byte[] payload() {
            return payload.clone();
        }
    }
}
