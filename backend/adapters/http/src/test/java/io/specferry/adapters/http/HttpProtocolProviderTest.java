package io.specferry.adapters.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.specferry.core.model.ObjectId;
import io.specferry.core.runner.ExecutionPorts;
import io.specferry.core.runner.RunChannel;
import io.specferry.core.runner.RunCommand;
import io.specferry.core.runner.RunEvent;
import io.specferry.core.runner.RunEventType;
import io.specferry.core.runner.RunHandle;
import io.specferry.core.runner.RunLimits;
import io.specferry.core.runner.RunPlan;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * HTTP 传输端到端测试：用 JDK 自带 {@link HttpServer} 起本地假服务，覆盖 docs/02 §2 的事件序、
 * 重复头、4xx 正文、预览截断、取消、超时与换行注入校验（不引入 mockwebserver）。
 */
class HttpProtocolProviderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final long MIB = 1024L * 1024L;
    private static final int CHUNK_SIZE = 64 * 1024;
    private static final int AWAIT_SECONDS = 15;
    private static final int SLOW_CHUNK_COUNT = 50;
    private static final int SLOW_CHUNK_INTERVAL_MS = 100;
    private static final int SLOW_CHUNK_BYTES = 8192;
    private static final long TIMEOUT_REQUEST_MS = 200L;
    private static final long STALL_MS = 1000L;
    private static final long NO_SUBSCRIBE_PROBE_MS = 300L;

    private final HttpProtocolProvider provider = new HttpProtocolProvider();

    private HttpServer server;
    private ExecutorService serverExecutor;
    private int port;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "specferry-test-server");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(serverExecutor);
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        serverExecutor.shutdownNow();
    }

    @Test
    void getEmitsResolvedHeadersBodyChunksThenSingleTerminal() throws Exception {
        byte[] body = "hello world".getBytes(StandardCharsets.UTF_8);
        server.createContext("/get", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "text/plain");
            respond(exchange, 200, body);
        });

        RunHandle handle = provider.start(plan(requestConfig("GET", url("/get"))), ports());
        List<RunEvent> events = subscribe(handle).await();

        List<String> types = types(events);
        assertThat(types).first().isEqualTo(RunEventType.RESOLVED);
        assertThat(types.get(1)).isEqualTo(RunEventType.HEADERS);
        assertThat(types.get(types.size() - 1)).isEqualTo(RunEventType.TERMINAL);
        assertThat(types.stream().filter(RunEventType.BODY_CHUNK::equals).count()).isGreaterThanOrEqualTo(1L);
        assertThat(events.get(0).channel()).isEqualTo(RunChannel.RUN);
        assertThat(events.get(1).channel()).isEqualTo(RunChannel.RESPONSE);

        assertThatSeqIsMonotonicFromOne(events);
        assertThat(types.stream().filter(RunEventType.TERMINAL::equals).count()).isEqualTo(1L);
        assertThat(events).allSatisfy(event -> assertThat(event.elapsedNanos()).isGreaterThanOrEqualTo(0L));

        JsonNode headersPayload = payload(events.get(1));
        assertThat(headersPayload.get("status").asInt()).isEqualTo(200);
        assertThat(headersPayload.get("contentType").asText()).isEqualTo("text/plain");

        assertThat(bodyOf(events)).isEqualTo("hello world");

        JsonNode terminal = payload(events.get(events.size() - 1));
        assertThat(terminal.get("state").asText()).isEqualTo("succeeded");
        assertThat(terminal.get("status").asInt()).isEqualTo(200);
        assertThat(terminal.get("bytes").asLong()).isEqualTo(body.length);
        assertThat(terminal.get("totalMs").asLong()).isGreaterThanOrEqualTo(0L);
        handle.close();
    }

    @Test
    void postSendsTemplateBodyAndHeadersToServer() throws Exception {
        AtomicReference<String> receivedBody = new AtomicReference<>();
        AtomicReference<String> receivedHeader = new AtomicReference<>();
        AtomicReference<String> receivedContentType = new AtomicReference<>();
        CountDownLatch captured = new CountDownLatch(1);
        server.createContext("/post", exchange -> {
            try {
                receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                receivedHeader.set(exchange.getRequestHeaders().getFirst("X-Test"));
                receivedContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
                respond(exchange, 200, "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            } finally {
                captured.countDown();
            }
        });

        ObjectNode config = requestConfig("POST", url("/post"));
        addHeader(config, "Content-Type", "application/json");
        addHeader(config, "X-Test", "template-value");
        setBody(config, "{\"name\":\"契舟\"}");

        RunHandle handle = provider.start(plan(config), ports());
        List<RunEvent> events = subscribe(handle).await();
        assertThat(captured.await(AWAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

        assertThat(receivedBody.get()).isEqualTo("{\"name\":\"契舟\"}");
        assertThat(receivedHeader.get()).isEqualTo("template-value");
        assertThat(receivedContentType.get()).isEqualTo("application/json");
        assertThat(payload(events.get(events.size() - 1)).get("state").asText()).isEqualTo("succeeded");
        handle.close();
    }

    @Test
    void duplicateResponseHeadersAreAllPreserved() throws Exception {
        server.createContext("/cookies", exchange -> {
            exchange.getResponseHeaders().add("Set-Cookie", "a=1; Path=/");
            exchange.getResponseHeaders().add("Set-Cookie", "b=2; Path=/");
            respond(exchange, 200, null);
        });

        RunHandle handle = provider.start(plan(requestConfig("GET", url("/cookies"))), ports());
        List<RunEvent> events = subscribe(handle).await();

        RunEvent headersEvent = events.stream()
                .filter(event -> RunEventType.HEADERS.equals(event.type()))
                .findFirst()
                .orElseThrow();
        List<String> cookies = new ArrayList<>();
        for (JsonNode header : payload(headersEvent).get("headers")) {
            if ("Set-Cookie".equalsIgnoreCase(header.get("name").asText())) {
                cookies.add(header.get("value").asText());
            }
        }
        assertThat(cookies).as("重复的 Set-Cookie 都应保留（JDK 服务端会把头名规范为 Title-Case）")
                .containsExactly("a=1; Path=/", "b=2; Path=/");
        handle.close();
    }

    @Test
    void http4xxStillSucceedsWithBodyVisible() throws Exception {
        byte[] body = "not found".getBytes(StandardCharsets.UTF_8);
        server.createContext("/missing", exchange -> respond(exchange, 404, body));

        RunHandle handle = provider.start(plan(requestConfig("GET", url("/missing"))), ports());
        List<RunEvent> events = subscribe(handle).await();

        List<String> types = types(events);
        assertThat(types.get(1)).isEqualTo(RunEventType.HEADERS);
        assertThat(payload(events.get(1)).get("status").asInt()).isEqualTo(404);
        assertThat(bodyOf(events)).isEqualTo("not found");

        JsonNode terminal = payload(events.get(events.size() - 1));
        assertThat(terminal.get("state").asText()).isEqualTo("succeeded");
        assertThat(terminal.get("status").asInt()).isEqualTo(404);
        handle.close();
    }

    @Test
    void oversizedBodyEmitsWarningAndStopsReading() throws Exception {
        byte[] big = new byte[(int) (3 * MIB)];
        for (int i = 0; i < big.length; i++) {
            big[i] = (byte) (i & 0x7F);
        }
        server.createContext("/big", exchange -> respond(exchange, 200, big));

        RunLimits limits = new RunLimits(32, 4 * MIB, Duration.ofSeconds(15),
                Duration.ofSeconds(10), Duration.ofSeconds(60), Duration.ofSeconds(60),
                MIB, Duration.ofMillis(50), 2000, 16 * MIB);
        RunHandle handle = provider.start(plan(requestConfig("GET", url("/big")), limits), ports());
        List<RunEvent> events = subscribe(handle).await();

        long chunkBytes = events.stream()
                .filter(event -> RunEventType.BODY_CHUNK.equals(event.type()))
                .mapToLong(event -> event.payload().length)
                .sum();
        assertThat(chunkBytes).as("预览量应恰好越过上限后停止").isGreaterThan(MIB);
        assertThat(chunkBytes).isLessThanOrEqualTo(MIB + CHUNK_SIZE);

        int warningIndex = -1;
        for (int i = 0; i < events.size(); i++) {
            if (RunEventType.WARNING.equals(events.get(i).type())) {
                warningIndex = i;
                break;
            }
        }
        assertThat(warningIndex).as("应发出 warning 截断事件").isGreaterThanOrEqualTo(1);
        JsonNode warning = payload(events.get(warningIndex));
        assertThat(warning.get("truncated").asBoolean()).isTrue();
        assertThat(warning.get("previewMaxBytes").asLong()).isEqualTo(MIB);
        assertThat(warning.get("readBytes").asLong()).isEqualTo(chunkBytes);
        assertThat(warning.get("contentLength").asLong()).isEqualTo(3 * MIB);

        assertThat(events.get(warningIndex + 1).type()).as("截断后不再读 body，直接进入终态")
                .isEqualTo(RunEventType.TERMINAL);
        JsonNode terminal = payload(events.get(warningIndex + 1));
        assertThat(terminal.get("state").asText()).isEqualTo("succeeded");
        assertThat(terminal.get("bytes").asLong()).isEqualTo(chunkBytes);
        handle.close();
    }

    @Test
    void cancelEmitsCanceledTerminalAndInterruptsServerWrite() throws Exception {
        AtomicReference<IOException> serverWriteFailure = new AtomicReference<>();
        byte[] chunk = new byte[SLOW_CHUNK_BYTES];
        server.createContext("/slow", exchange -> {
            try {
                exchange.sendResponseHeaders(200, (long) SLOW_CHUNK_BYTES * SLOW_CHUNK_COUNT);
                OutputStream out = exchange.getResponseBody();
                for (int i = 0; i < SLOW_CHUNK_COUNT && serverWriteFailure.get() == null; i++) {
                    out.write(chunk);
                    out.flush();
                    TimeUnit.MILLISECONDS.sleep(SLOW_CHUNK_INTERVAL_MS);
                }
            } catch (IOException e) {
                serverWriteFailure.set(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });

        RunHandle handle = provider.start(plan(requestConfig("GET", url("/slow"))), ports());
        EventCollector collector = subscribe(handle);
        awaitUntil("应先收到至少一个 body.chunk", () -> !collector.bodyChunks().isEmpty());

        handle.cancel("用户取消");
        List<RunEvent> events = collector.await();

        JsonNode terminal = payload(events.get(events.size() - 1));
        assertThat(terminal.get("state").asText()).isEqualTo("canceled");
        assertThat(terminal.get("reason").asText()).isEqualTo("用户取消");

        awaitUntil("取消后服务端写入应因连接中断而失败", () -> serverWriteFailure.get() != null);
        assertThat(serverWriteFailure.get()).isNotNull();
        handle.close();
    }

    @Test
    void slowEndpointTimesOutWithTimedOutTerminal() throws Exception {
        byte[] body = "late".getBytes(StandardCharsets.UTF_8);
        server.createContext("/stall", exchange -> {
            try {
                TimeUnit.MILLISECONDS.sleep(STALL_MS);
                respond(exchange, 200, body);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                exchange.close();
            }
        });

        RunLimits limits = new RunLimits(32, 4 * MIB, Duration.ofSeconds(15),
                Duration.ofSeconds(10), Duration.ofMillis(TIMEOUT_REQUEST_MS), Duration.ofSeconds(60),
                2 * MIB, Duration.ofMillis(50), 2000, 16 * MIB);
        RunHandle handle = provider.start(plan(requestConfig("GET", url("/stall")), limits), ports());
        List<RunEvent> events = subscribe(handle).await();

        assertThat(events).isNotEmpty();
        JsonNode terminal = payload(events.get(events.size() - 1));
        assertThat(terminal.get("state").asText()).isEqualTo("timed_out");
        assertThat(terminal.has("errorClass")).isTrue();
        handle.close();
    }

    @Test
    void headerValueWithLineBreakIsRejectedAtStart() {
        ObjectNode lfConfig = requestConfig("GET", url("/any"));
        addHeader(lfConfig, "X-Evil", "bad\nvalue");
        assertThatThrownBy(() -> provider.start(plan(lfConfig), ports()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("X-Evil");

        ObjectNode crConfig = requestConfig("GET", url("/any"));
        addHeader(crConfig, "X-Evil", "bad\rvalue");
        assertThatThrownBy(() -> provider.start(plan(crConfig), ports()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("X-Evil");
    }

    @Test
    void handleCreationDoesNotSendRequestUntilSubscribed() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        server.createContext("/quiet", exchange -> {
            hits.incrementAndGet();
            respond(exchange, 200, "ok".getBytes(StandardCharsets.UTF_8));
        });

        RunHandle handle = provider.start(plan(requestConfig("GET", url("/quiet"))), ports());
        TimeUnit.MILLISECONDS.sleep(NO_SUBSCRIBE_PROBE_MS);
        assertThat(hits.get()).as("订阅前不应发出请求").isZero();

        handle.close();
        TimeUnit.MILLISECONDS.sleep(NO_SUBSCRIBE_PROBE_MS);
        assertThat(hits.get()).as("close 后也不应发出请求").isZero();
    }

    @Test
    void sendCommandIsRejectedAndAckIsAccepted() throws Exception {
        server.createContext("/send", exchange -> respond(exchange, 200, "ok".getBytes(StandardCharsets.UTF_8)));

        RunHandle handle = provider.start(plan(requestConfig("GET", url("/send"))), ports());
        assertThatThrownBy(() -> handle.accept(new RunCommand.Send("frame".getBytes(StandardCharsets.UTF_8), true)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Send");
        handle.accept(new RunCommand.Ack(3));

        List<RunEvent> events = subscribe(handle).await();
        assertThat(events.get(events.size() - 1).type()).isEqualTo(RunEventType.TERMINAL);
        handle.close();
    }

    // ------------------------------------------------------------------
    // 测试基础设施
    // ------------------------------------------------------------------

    private String url(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    private RunPlan plan(ObjectNode protocolConfig) {
        return plan(protocolConfig, RunLimits.defaults());
    }

    private RunPlan plan(ObjectNode protocolConfig, RunLimits limits) {
        return new RunPlan(UUID.randomUUID(), ObjectId.newId(), 1L,
                MAPPER.createObjectNode(), protocolConfig, limits);
    }

    private ExecutionPorts ports() {
        return new ExecutionPorts() {
            @Override
            public Clock clock() {
                return Clock.systemUTC();
            }

            @Override
            public BooleanSupplier cancellation() {
                return () -> false;
            }
        };
    }

    private static ObjectNode requestConfig(String method, String url) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("method", method);
        request.put("url", url);
        ObjectNode config = MAPPER.createObjectNode();
        config.set("request", request);
        return config;
    }

    private static void addHeader(ObjectNode config, String name, String value) {
        ObjectNode header = ((ObjectNode) config.get("request")).withArray("headers").addObject();
        header.put("name", name);
        header.put("value", value);
    }

    private static void setBody(ObjectNode config, String body) {
        ((ObjectNode) config.get("request")).put("body", body);
    }

    private static EventCollector subscribe(RunHandle handle) {
        EventCollector collector = new EventCollector();
        handle.events().subscribe(collector);
        return collector;
    }

    private static List<String> types(List<RunEvent> events) {
        return events.stream().map(RunEvent::type).toList();
    }

    private static void assertThatSeqIsMonotonicFromOne(List<RunEvent> events) {
        for (int i = 0; i < events.size(); i++) {
            assertThat(events.get(i).seq()).as("第 %d 个事件的序号", i).isEqualTo(i + 1L);
        }
    }

    private static String bodyOf(List<RunEvent> events) {
        return events.stream()
                .filter(event -> RunEventType.BODY_CHUNK.equals(event.type()))
                .map(event -> new String(event.payload(), StandardCharsets.UTF_8))
                .reduce("", String::concat);
    }

    private static JsonNode payload(RunEvent event) {
        try {
            return MAPPER.readTree(event.payload());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void awaitUntil(String description, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("等待超时: " + description);
            }
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }

    /** 假服务响应工具：body 为 null 表示无响应体；客户端提前断开（截断/取消）时写失败忽略。 */
    private static void respond(HttpExchange exchange, int status, byte[] body) {
        try {
            if (body == null) {
                exchange.sendResponseHeaders(status, -1);
                return;
            }
            exchange.sendResponseHeaders(status, body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
        } catch (IOException ignored) {
            // 客户端可能已断开（预览截断/取消/超时），忽略
        } finally {
            exchange.close();
        }
    }

    /** 收集全部事件；终态或异常时放行 await。 */
    private static final class EventCollector implements Flow.Subscriber<RunEvent> {

        private final List<RunEvent> events = new CopyOnWriteArrayList<>();
        private final CountDownLatch done = new CountDownLatch(1);
        private volatile Throwable error;

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(RunEvent item) {
            events.add(item);
            if (RunEventType.TERMINAL.equals(item.type())) {
                done.countDown();
            }
        }

        @Override
        public void onError(Throwable throwable) {
            error = throwable;
            done.countDown();
        }

        @Override
        public void onComplete() {
            // 终态与异常均已在 onNext/onError 记录
        }

        List<RunEvent> await() throws InterruptedException {
            assertThat(done.await(AWAIT_SECONDS, TimeUnit.SECONDS))
                    .as("应在 %d 秒内收到终态", AWAIT_SECONDS).isTrue();
            assertThat(error).as("事件流不应异常结束").isNull();
            return events;
        }

        List<RunEvent> bodyChunks() {
            return events.stream().filter(event -> RunEventType.BODY_CHUNK.equals(event.type())).toList();
        }
    }
}
