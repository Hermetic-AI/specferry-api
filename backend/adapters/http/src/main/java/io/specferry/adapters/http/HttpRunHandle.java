package io.specferry.adapters.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.runner.ExecutionPorts;
import io.specferry.core.runner.RunChannel;
import io.specferry.core.runner.RunCommand;
import io.specferry.core.runner.RunEvent;
import io.specferry.core.runner.RunEventType;
import io.specferry.core.runner.RunHandle;
import io.specferry.core.runner.RunLimits;
import io.specferry.core.runner.RunPlan;
import okhttp3.Call;
import okhttp3.Headers;
import okhttp3.HttpUrl;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * HTTP 运行句柄（docs/02 §2「执行内核」）。
 *
 * <p>事件流基于 {@link SubmissionPublisher}：
 *
 * <ul>
 *   <li><b>首次订阅才触发执行</b>：{@code start()} 只做校验与装配，不产生网络 I/O；首次
 *       {@code events().subscribe(...)} 才在独立守护线程上发起 OkHttp 调用，此后多路订阅共享同一次执行；</li>
 *   <li>序号从 1 起单调递增；终态恰出现一次，随后流正常结束（onComplete）；</li>
 *   <li>{@code elapsedNanos} 取自 {@link ExecutionPorts#clock()}，时钟回拨时钳制为非负。</li>
 * </ul>
 *
 * <p>事件序列与终态语义：
 *
 * <ul>
 *   <li>{@code resolved}（channel=run）：目标 host:port，掩码前原样呈现，脱敏是上层职责；</li>
 *   <li>{@code headers}（channel=response）：status、message、含重复头的 headers 数组、contentType；</li>
 *   <li>{@code body.chunk}（channel=response）：每片不超过 64 KiB；累计超过
 *       {@link RunLimits#previewMaxBytes()} 后停止读取并先发一条 {@code warning}（docs/02 §2.2：
 *       响应前 2 MiB 预览）；</li>
 *   <li>{@code terminal}（channel=run）：HTTP 4xx/5xx 属正常响应，终态为 {@code succeeded}；
 *       连接/读写失败为 {@code failed}；超时为 {@code timed_out}；取消为 {@code canceled}。</li>
 * </ul>
 *
 * <p>取消来源有三：{@link #cancel(String)}、{@link RunCommand.Cancel} 命令与
 * {@link ExecutionPorts#cancellation()} 信号（执行主循环轮询，见 docs/02 §2「取消须关闭流」）。
 * 取消立即中断调用并释放连接。
 *
 * <p>控制命令：{@link RunCommand.Ack} 仅推进内部确认水位（背压计数，docs/02 §1.2 的未确认窗口由
 * Bridge 统计）；{@link RunCommand.Send} 在 HTTP 传输无意义——HTTP 是一问一答协议，没有连接内上行帧，
 * 抛 {@link IllegalStateException}。{@link #close()} 幂等：取消调用、停止执行线程并关闭事件流。
 */
public final class HttpRunHandle implements RunHandle {

    /** 响应体分片上限（docs/02 §2：body.chunk 帧粒度）。 */
    private static final int CHUNK_SIZE = 64 * 1024;

    private static final long NANOS_PER_MS = 1_000_000L;

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String KEY_HOST = "host";
    private static final String KEY_PORT = "port";
    private static final String KEY_SCHEME = "scheme";
    private static final String KEY_STATUS = "status";
    private static final String KEY_MESSAGE = "message";
    private static final String KEY_HEADERS = "headers";
    private static final String KEY_NAME = "name";
    private static final String KEY_VALUE = "value";
    private static final String KEY_CONTENT_TYPE = "contentType";
    private static final String KEY_STATE = "state";
    private static final String KEY_BYTES = "bytes";
    private static final String KEY_TOTAL_MS = "totalMs";
    private static final String KEY_ERROR_CLASS = "errorClass";
    private static final String KEY_REASON = "reason";
    private static final String KEY_TRUNCATED = "truncated";
    private static final String KEY_PREVIEW_MAX_BYTES = "previewMaxBytes";
    private static final String KEY_READ_BYTES = "readBytes";
    private static final String KEY_CONTENT_LENGTH = "contentLength";

    private static final String STATE_SUCCEEDED = "succeeded";
    private static final String STATE_FAILED = "failed";
    private static final String STATE_TIMED_OUT = "timed_out";
    private static final String STATE_CANCELED = "canceled";

    /** ports.cancellation() 触发取消时终态里呈现的原因。 */
    private static final String REASON_CANCELLATION_PORT = "execution-ports.cancellation";

    private static final String THREAD_NAME_PREFIX = "specferry-http-run-";

    private static final String TIMEOUT_THREAD_NAME = "specferry-http-request-timeout";

    /**
     * 共享的请求总超时调度器（守护线程）：docs/02 §2.2 的「普通请求 60 秒」用整次调用超时表达。
     * 不用 OkHttp 的 callTimeout——它在超时时的实现是取消调用，与显式取消无法区分终态。
     */
    private static final ScheduledExecutorService REQUEST_TIMEOUT_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, TIMEOUT_THREAD_NAME);
                thread.setDaemon(true);
                return thread;
            });

    private final RunPlan plan;
    private final ExecutionPorts ports;
    private final Call call;
    private final SubmissionPublisher<RunEvent> publisher;
    private final ExecutorService executor;
    private final Instant startInstant;

    /** 事件序号：从 1 起单调递增（docs/02 §2）。 */
    private final AtomicLong seq = new AtomicLong();

    /** 已确认水位：accept(Ack) 推进，仅作背压计数。 */
    private final AtomicLong ackedSeq = new AtomicLong();

    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean terminalEmitted = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean requestTimedOut = new AtomicBoolean();
    private final AtomicReference<String> cancelReason = new AtomicReference<>();

    /** 请求总超时任务；执行结束后取消，避免悬挂。 */
    private volatile ScheduledFuture<?> timeoutTask;

    HttpRunHandle(RunPlan plan, ExecutionPorts ports, Call call) {
        this.plan = Objects.requireNonNull(plan, "plan must not be null");
        this.ports = Objects.requireNonNull(ports, "ports must not be null");
        this.call = Objects.requireNonNull(call, "call must not be null");
        this.startInstant = ports.clock().instant();
        this.publisher = new SubmissionPublisher<>();
        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, THREAD_NAME_PREFIX + plan.runId());
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * 事件流。首次订阅触发执行；流在终态事件之后正常结束。订阅发生在 close() 之后时直接收到 onComplete。
     */
    @Override
    public Flow.Publisher<RunEvent> events() {
        return subscriber -> {
            if (started.compareAndSet(false, true) && !closed.get()) {
                try {
                    executor.execute(this::executeRun);
                } catch (RejectedExecutionException alreadyClosed) {
                    // close() 先于订阅发生：不再执行，仅下发 onComplete
                }
            }
            publisher.subscribe(subscriber);
        };
    }

    /**
     * 接受控制命令：Ack 推进确认水位；Cancel 等价于 {@link #cancel(String)}；
     * Send 对 HTTP 传输无意义，抛 {@link IllegalStateException}。
     */
    @Override
    public void accept(RunCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        if (command instanceof RunCommand.Ack ack) {
            ackedSeq.accumulateAndGet(ack.uptoSeq(), Math::max);
            return;
        }
        if (command instanceof RunCommand.Cancel cancel) {
            cancel(cancel.reason());
            return;
        }
        if (command instanceof RunCommand.Send) {
            throw new IllegalStateException("HTTP 传输不支持连接内发送：Send 仅适用于 WS/MCP/A2A 等长连接协议");
        }
        throw new IllegalArgumentException("未知命令: " + command.getClass().getName());
    }

    /** 取消运行并记录原因；重复调用安全，原因以第一次为准。 */
    @Override
    public void cancel(String reason) {
        cancelReason.compareAndSet(null, reason);
        call.cancel();
    }

    /** 释放句柄持有的全部资源：取消调用、停止执行线程并关闭事件流，幂等。 */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        cancelRequestTimeout();
        call.cancel();
        executor.shutdownNow();
        publisher.close();
    }

    private void executeRun() {
        scheduleRequestTimeout();
        try {
            emitResolved();
            if (pollCancellation()) {
                emitTerminalCanceled(cancelReason.get());
                return;
            }
            try (Response response = call.execute()) {
                emitHeaders(response);
                long readBytes = streamPreview(response);
                emitTerminalSucceeded(response.code(), readBytes);
            }
        } catch (IOException e) {
            onTransportFailure(e);
        } catch (RuntimeException e) {
            emitTerminalFailed(e.getClass().getName(), e.getMessage());
        } finally {
            cancelRequestTimeout();
            publisher.close();
            executor.shutdown();
        }
    }

    /** 调度请求总超时：到点后标记 timed_out 并取消调用，打断阻塞中的连接与读取。 */
    private void scheduleRequestTimeout() {
        long requestTimeoutMs = Math.max(0L, plan.limits().requestTimeout().toMillis());
        timeoutTask = REQUEST_TIMEOUT_SCHEDULER.schedule(() -> {
            if (terminalEmitted.get() || closed.get()) {
                return;
            }
            requestTimedOut.set(true);
            call.cancel();
        }, requestTimeoutMs, TimeUnit.MILLISECONDS);
    }

    private void cancelRequestTimeout() {
        ScheduledFuture<?> scheduled = timeoutTask;
        if (scheduled != null) {
            scheduled.cancel(false);
        }
    }

    /**
     * 终态裁决：请求总超时优先（已显式标记并取消）；其次显式/端口取消；再次空闲读与连接超时
     * （OkHttp 抛 SocketTimeoutException）；其余 IOException 一律 failed。
     */
    private void onTransportFailure(IOException e) {
        if (requestTimedOut.get()) {
            emitTerminalTimedOut(e.getClass().getName(), e.getMessage());
        } else if (call.isCanceled()) {
            emitTerminalCanceled(cancelReason.get());
        } else if (e instanceof SocketTimeoutException) {
            emitTerminalTimedOut(e.getClass().getName(), e.getMessage());
        } else {
            emitTerminalFailed(e.getClass().getName(), e.getMessage());
        }
    }

    /**
     * 流式读取响应体并拆为 body.chunk 事件；累计超过预览上限后发 warning 并停止读取。
     * 返回实际读取的字节数（预览量）。
     */
    private long streamPreview(Response response) throws IOException {
        RunLimits limits = plan.limits();
        ResponseBody body = response.body();
        if (body == null) {
            return 0L;
        }
        long previewMaxBytes = limits.previewMaxBytes();
        long readBytes = 0L;
        byte[] buffer = new byte[CHUNK_SIZE];
        try (InputStream in = body.byteStream()) {
            while (true) {
                pollCancellation();
                int n = in.read(buffer);
                if (n < 0) {
                    break;
                }
                if (n == 0) {
                    continue;
                }
                publish(newEvent(RunEventType.BODY_CHUNK, RunChannel.RESPONSE, Arrays.copyOf(buffer, n)));
                readBytes += n;
                if (readBytes > previewMaxBytes) {
                    emitPreviewTruncated(previewMaxBytes, readBytes, response);
                    break;
                }
            }
        }
        return readBytes;
    }

    /**
     * 检查取消信号：显式 {@link #cancel(String)} 已令 {@code call.isCanceled()} 为真；
     * ports.cancellation() 为真时补一次 {@code call.cancel()}，阻塞中的下一次读取随即抛出
     * IOException 并统一走取消终态。
     */
    private boolean pollCancellation() {
        if (call.isCanceled()) {
            return true;
        }
        if (ports.cancellation().getAsBoolean()) {
            cancelReason.compareAndSet(null, REASON_CANCELLATION_PORT);
            call.cancel();
            return true;
        }
        return false;
    }

    private void emitResolved() {
        HttpUrl url = call.request().url();
        ObjectNode node = JSON.createObjectNode();
        node.put(KEY_SCHEME, url.scheme());
        node.put(KEY_HOST, url.host());
        node.put(KEY_PORT, url.port());
        publish(newEvent(RunEventType.RESOLVED, RunChannel.RUN, jsonBytes(node)));
    }

    private void emitHeaders(Response response) {
        ObjectNode node = JSON.createObjectNode();
        node.put(KEY_STATUS, response.code());
        node.put(KEY_MESSAGE, response.message());
        node.put(KEY_CONTENT_TYPE, response.header("Content-Type"));
        Headers responseHeaders = response.headers();
        ArrayNode array = node.putArray(KEY_HEADERS);
        for (int i = 0; i < responseHeaders.size(); i++) {
            ObjectNode header = array.addObject();
            header.put(KEY_NAME, responseHeaders.name(i));
            header.put(KEY_VALUE, responseHeaders.value(i));
        }
        publish(newEvent(RunEventType.HEADERS, RunChannel.RESPONSE, jsonBytes(node)));
    }

    private void emitPreviewTruncated(long previewMaxBytes, long readBytes, Response response) {
        ObjectNode node = JSON.createObjectNode();
        node.put(KEY_MESSAGE, "响应体超过预览上限，已停止读取剩余内容");
        node.put(KEY_TRUNCATED, true);
        node.put(KEY_PREVIEW_MAX_BYTES, previewMaxBytes);
        node.put(KEY_READ_BYTES, readBytes);
        String contentLength = response.header("Content-Length");
        if (contentLength != null) {
            try {
                node.put(KEY_CONTENT_LENGTH, Long.parseLong(contentLength.trim()));
            } catch (NumberFormatException invalidHeader) {
                // Content-Length 非法时省略该字段
            }
        }
        publish(newEvent(RunEventType.WARNING, RunChannel.RUN, jsonBytes(node)));
    }

    private void emitTerminalSucceeded(int status, long readBytes) {
        if (!terminalEmitted.compareAndSet(false, true)) {
            return;
        }
        ObjectNode node = JSON.createObjectNode();
        node.put(KEY_STATE, STATE_SUCCEEDED);
        node.put(KEY_STATUS, status);
        node.put(KEY_BYTES, readBytes);
        node.put(KEY_TOTAL_MS, elapsedNanos() / NANOS_PER_MS);
        publishTerminal(node);
    }

    private void emitTerminalFailed(String errorClass, String message) {
        if (!terminalEmitted.compareAndSet(false, true)) {
            return;
        }
        ObjectNode node = JSON.createObjectNode();
        node.put(KEY_STATE, STATE_FAILED);
        node.put(KEY_ERROR_CLASS, errorClass);
        node.put(KEY_MESSAGE, message == null ? "" : message);
        publishTerminal(node);
    }

    private void emitTerminalTimedOut(String errorClass, String message) {
        if (!terminalEmitted.compareAndSet(false, true)) {
            return;
        }
        ObjectNode node = JSON.createObjectNode();
        node.put(KEY_STATE, STATE_TIMED_OUT);
        node.put(KEY_ERROR_CLASS, errorClass);
        node.put(KEY_MESSAGE, message == null ? "" : message);
        publishTerminal(node);
    }

    private void emitTerminalCanceled(String reason) {
        if (!terminalEmitted.compareAndSet(false, true)) {
            return;
        }
        ObjectNode node = JSON.createObjectNode();
        node.put(KEY_STATE, STATE_CANCELED);
        if (reason != null) {
            node.put(KEY_REASON, reason);
        }
        publishTerminal(node);
    }

    private void publishTerminal(ObjectNode node) {
        publish(newEvent(RunEventType.TERMINAL, RunChannel.RUN, jsonBytes(node)));
    }

    private RunEvent newEvent(String type, String channel, byte[] payload) {
        return new RunEvent(plan.runId(), seq.incrementAndGet(), elapsedNanos(), type, channel, payload);
    }

    /** 运行开始以来的纳秒数；时钟回拨时钳制为非负。 */
    private long elapsedNanos() {
        return Math.max(0L, Duration.between(startInstant, ports.clock().instant()).toNanos());
    }

    private byte[] jsonBytes(ObjectNode node) {
        try {
            return JSON.writeValueAsBytes(node);
        } catch (IOException e) {
            throw new UncheckedIOException("payload 序列化失败", e);
        }
    }

    private void publish(RunEvent event) {
        if (closed.get()) {
            return;
        }
        try {
            publisher.submit(event);
        } catch (IllegalStateException publisherClosed) {
            // close() 与 submit 的竞争：已关闭则放弃投递
        }
    }
}
