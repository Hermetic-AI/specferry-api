package io.specferry.adapters.mysql;

import io.specferry.core.model.ObjectId;
import io.specferry.core.model.revision.OutboxHandler;
import io.specferry.core.model.revision.OutboxMessage;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.ByteBuffer;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link JdbcOutboxDispatcher} 的真实 MySQL 集成测试（docs/01 §4 outbox、§5 恢复语义）。
 * 纯 JUnit 直连，不起 Spring 容器，手工 DataSource + Flyway 模式对齐 {@link JdbcRevisionStoreIT}。
 *
 * <p>覆盖：wait_attempt 与 attempt 分离（缺失 handler 多轮不烧业务重试预算、handler 上线后正常投递）、
 * leaseToken 所有权守卫（租约过期后旧 token 迟到完成不能覆盖新租约）、两个 worker 竞争、
 * 仅观察 handler 置 OBSERVED、过期租约回收清空 lease_token。
 *
 * <p>需要环境变量 {@code SF_IT_MYSQL_URL} / {@code SF_IT_MYSQL_USER} / {@code SF_IT_MYSQL_PASSWORD}；
 * 未设置 {@code SF_IT_MYSQL_URL} 时整类跳过，默认构建（无外部依赖）保持全绿。
 */
@EnabledIfEnvironmentVariable(named = JdbcOutboxDispatcherIT.ENV_URL, matches = ".+")
class JdbcOutboxDispatcherIT {

    static final String ENV_URL = "SF_IT_MYSQL_URL";
    private static final String ENV_USER = "SF_IT_MYSQL_USER";
    private static final String ENV_PASSWORD = "SF_IT_MYSQL_PASSWORD";

    private static final String STATE_PENDING = "PENDING";
    private static final String STATE_LEASED = "LEASED";
    private static final String STATE_DISPATCHED = "DISPATCHED";
    private static final String STATE_OBSERVED = "OBSERVED";
    private static final String STATE_FAILED = "FAILED";

    private static final String TYPE_APPLIED = "change.applied";
    private static final String TYPE_UNKNOWN = "sync.unknown";

    private static final String INSERT_OUTBOX_ROW =
            "INSERT INTO outbox(event_id, project_id, line_id, rev, type, state, next_try, lease_until, attempt, payload)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        dataSource = new DriverManagerDataSource(
                requireEnv(ENV_URL), requireEnv(ENV_USER), requireEnv(ENV_PASSWORD));
        Flyway.configure().dataSource(dataSource).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        // 投递器按「全局到期行」拉取（生产语义）：先清场再播种，避免其他 IT/上次运行遗留的
        // 即时到期 PENDING 行混入 pollOnce 的次数断言（共享同一 MySQL 实例时的既有前提）。
        jdbc.update("DELETE FROM outbox");
    }

    @Test
    void pendingEventIsDispatchedExactlyOnce() {
        ObjectId projectId = ObjectId.newId();
        ObjectId lineId = ObjectId.newId();
        UUID eventId = UUID.randomUUID();
        insertOutbox(eventId, projectId, lineId, 7L, TYPE_APPLIED, STATE_PENDING,
                utcNow().minusSeconds(1), null, 0, "{\"origin\":\"it\"}");
        RecordingHandler handler = new RecordingHandler(TYPE_APPLIED, "it-recorder", false);
        JdbcOutboxDispatcher dispatcher = dispatcher(handler);

        assertThat(dispatcher.pollOnce()).isEqualTo(1);

        OutboxStateView row = stateOf(eventId);
        assertThat(row.state()).isEqualTo(STATE_DISPATCHED);
        assertThat(row.attempt()).isEqualTo(1);
        assertThat(row.waitAttempt()).isZero();
        assertThat(row.leaseUntil()).isNull();
        assertThat(row.leaseToken()).isNull();
        assertThat(row.handlerName()).isEqualTo("it-recorder");
        assertThat(row.lastError()).isNull();

        // 事件按端口消息送达，载荷原样透传
        assertThat(handler.received).hasSize(1);
        OutboxMessage message = handler.received.get(0);
        assertThat(message.eventId()).isEqualTo(eventId);
        assertThat(message.projectId()).isEqualTo(projectId);
        assertThat(message.lineId()).isEqualTo(lineId);
        assertThat(message.rev()).isEqualTo(7L);
        assertThat(message.type()).isEqualTo(TYPE_APPLIED);
        assertThat(message.payload()).isNotNull();
        assertThat(message.payload().path("origin").asText()).isEqualTo("it");

        // 幂等由实现方保证；投递器保证不重复派发已 DISPATCHED 的行
        assertThat(dispatcher.pollOnce()).isZero();
        assertThat(handler.received).hasSize(1);
    }

    @Test
    void observationalHandlerMarksObservedTerminalState() {
        UUID eventId = insertDueEvent(0);
        RecordingHandler handler = new RecordingHandler(TYPE_APPLIED, "log", true);
        JdbcOutboxDispatcher dispatcher = dispatcher(handler);

        assertThat(dispatcher.pollOnce()).isEqualTo(1);

        OutboxStateView row = stateOf(eventId);
        assertThat(row.state()).isEqualTo(STATE_OBSERVED);
        assertThat(row.attempt()).isEqualTo(1);
        assertThat(row.waitAttempt()).isZero();
        assertThat(row.leaseUntil()).isNull();
        assertThat(row.leaseToken()).isNull();
        assertThat(row.handlerName()).isEqualTo("log");
        assertThat(handler.received).hasSize(1);

        // OBSERVED 为终态：不再被拉取
        assertThat(dispatcher.pollOnce()).isZero();
    }

    @Test
    void failingHandlerReturnsToPendingWithBackoffAndAttemptIncrement() {
        UUID eventId = insertDueEvent(0);
        RecordingHandler handler = new RecordingHandler(TYPE_APPLIED, "failing-handler", false);
        handler.failNextWith(new IllegalStateException("git down"));
        JdbcOutboxDispatcher dispatcher = dispatcher(handler);

        LocalDateTime before = utcNow();
        assertThat(dispatcher.pollOnce()).isEqualTo(1);

        OutboxStateView row = stateOf(eventId);
        assertThat(row.state()).isEqualTo(STATE_PENDING);
        assertThat(row.attempt()).isEqualTo(1);
        assertThat(row.waitAttempt()).isZero();
        assertThat(row.leaseUntil()).isNull();
        assertThat(row.leaseToken()).isNull();
        assertThat(row.handlerName()).isEqualTo("failing-handler");
        assertThat(row.lastError()).contains("git down");
        // 指数退避：本次投递序号 1 → 5s，next_try 后移到未来（窗口留余量防时钟抖动）
        assertThat(row.nextTry()).isAfter(before.plusSeconds(3));
        assertThat(row.nextTry()).isBefore(before.plusSeconds(30));
        // 无载荷事件按 null 语义送达
        assertThat(handler.received).hasSize(1);
        assertThat(handler.received.get(0).payload()).isNull();
    }

    @Test
    void attemptBeyondMaxMarksFailedAndStopsDispatching() {
        // attempt 打满：认领时 attempt=10，业务投递序号 11 超过 maxAttempts=10 → 终态 FAILED 留现场，不再调用 handler
        UUID eventId = insertDueEvent(JdbcOutboxDispatcher.DEFAULT_MAX_ATTEMPTS);
        RecordingHandler handler = new RecordingHandler(TYPE_APPLIED, "max-attempt-handler", false);
        JdbcOutboxDispatcher dispatcher = dispatcher(handler);

        assertThat(dispatcher.pollOnce()).isEqualTo(1);

        OutboxStateView row = stateOf(eventId);
        assertThat(row.state()).isEqualTo(STATE_FAILED);
        assertThat(row.attempt()).isEqualTo(JdbcOutboxDispatcher.DEFAULT_MAX_ATTEMPTS + 1);
        assertThat(row.leaseUntil()).isNull();
        assertThat(row.leaseToken()).isNull();
        assertThat(row.handlerName()).isEqualTo("max-attempt-handler");
        assertThat(row.lastError()).isNotBlank();
        assertThat(handler.received).isEmpty();

        // 终态不再被拉取
        assertThat(dispatcher.pollOnce()).isZero();
    }

    @Test
    void missingHandlerWaitsMultipleRoundsWithoutBurningAttemptThenDeliversWhenHandlerArrives() {
        UUID eventId = insertDueEvent(0);
        RecordingHandler appliedHandler = new RecordingHandler(TYPE_APPLIED, "late-handler", false);
        // 初始只有其它类型的 handler：change.applied 无匹配 handler
        JdbcOutboxDispatcher withoutConsumer = dispatcher(new RecordingHandler(TYPE_UNKNOWN, "other", false));

        LocalDateTime before = utcNow();
        assertThat(withoutConsumer.pollOnce()).isEqualTo(1);

        OutboxStateView firstWait = stateOf(eventId);
        assertThat(firstWait.state()).isEqualTo(STATE_PENDING);
        assertThat(firstWait.attempt()).isZero();
        assertThat(firstWait.waitAttempt()).isEqualTo(1);
        assertThat(firstWait.leaseUntil()).isNull();
        assertThat(firstWait.leaseToken()).isNull();
        assertThat(firstWait.handlerName()).isNull();
        // 冷却 60s：避免无 handler 类型的热循环
        assertThat(firstWait.nextTry()).isAfter(before.plusSeconds(55));
        assertThat(firstWait.nextTry()).isBefore(before.plusSeconds(90));
        assertThat(appliedHandler.received).isEmpty();

        // 第二轮等待（把 next_try 拨回到期）：attempt 仍不变，wait_attempt 递增
        makeDue(eventId);
        assertThat(withoutConsumer.pollOnce()).isEqualTo(1);
        OutboxStateView secondWait = stateOf(eventId);
        assertThat(secondWait.state()).isEqualTo(STATE_PENDING);
        assertThat(secondWait.attempt()).isZero();
        assertThat(secondWait.waitAttempt()).isEqualTo(2);

        // 消费者上线后：此前多轮等待未消耗业务重试预算，事件正常投递
        makeDue(eventId);
        JdbcOutboxDispatcher withConsumer = dispatcher(appliedHandler);
        assertThat(withConsumer.pollOnce()).isEqualTo(1);

        OutboxStateView delivered = stateOf(eventId);
        assertThat(delivered.state()).isEqualTo(STATE_DISPATCHED);
        assertThat(delivered.attempt()).isEqualTo(1);
        assertThat(delivered.waitAttempt()).isEqualTo(2);
        assertThat(delivered.leaseToken()).isNull();
        assertThat(delivered.handlerName()).isEqualTo("late-handler");
        assertThat(appliedHandler.received).hasSize(1);
    }

    @Test
    void expiredLeaseIsRecycledAndClaimedWhileActiveLeaseUntouched() {
        // 过期租约：回收为 PENDING（回收不增 attempt、清空旧 lease_token）后重新认领投递
        UUID expiredId = insertEvent(5L, STATE_LEASED, utcNow().minusSeconds(10), utcNow().minusSeconds(1), 3);
        UUID oldToken = UUID.randomUUID();
        setLeaseToken(expiredId, oldToken);
        // 未过期租约：不属于本轮拉取范围，原样保留（含其 lease_token）
        UUID activeId = insertEvent(6L, STATE_LEASED, utcNow().minusSeconds(10), utcNow().plusSeconds(30), 2);
        UUID activeToken = UUID.randomUUID();
        setLeaseToken(activeId, activeToken);
        RecordingHandler handler = new RecordingHandler(TYPE_APPLIED, "recycle-handler", false);
        JdbcOutboxDispatcher dispatcher = dispatcher(handler);

        assertThat(dispatcher.pollOnce()).isEqualTo(1);

        OutboxStateView expired = stateOf(expiredId);
        assertThat(expired.state()).isEqualTo(STATE_DISPATCHED);
        assertThat(expired.attempt()).isEqualTo(4);
        assertThat(expired.leaseToken()).isNull();
        OutboxStateView active = stateOf(activeId);
        assertThat(active.state()).isEqualTo(STATE_LEASED);
        assertThat(active.attempt()).isEqualTo(2);
        assertThat(active.leaseToken()).isEqualTo(activeToken);
        assertThat(handler.received).hasSize(1);
        assertThat(handler.received.get(0).eventId()).isEqualTo(expiredId);

        // 旧租约 token 的迟到完成不能覆盖新租约结果：WHERE lease_token 不匹配，影响 0 行
        int stale = jdbc.update(JdbcOutboxDispatcher.SQL_MARK_DISPATCHED, "stale-worker",
                uuidBytes(expiredId), uuidBytes(oldToken));
        assertThat(stale).isZero();
        OutboxStateView unchanged = stateOf(expiredId);
        assertThat(unchanged.state()).isEqualTo(STATE_DISPATCHED);
        assertThat(unchanged.attempt()).isEqualTo(4);
        assertThat(unchanged.handlerName()).isEqualTo("recycle-handler");
    }

    @Test
    void twoWorkersRaceAndLateOldLeaseResultCannotOverwriteNewLease() throws Exception {
        UUID eventId = insertDueEvent(0);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        RecordingHandler slowWorker = new RecordingHandler(TYPE_APPLIED, "worker-a", false);
        slowWorker.blockInside(entered, release);
        RecordingHandler fastWorker = new RecordingHandler(TYPE_APPLIED, "worker-b", false);
        JdbcOutboxDispatcher workerA = dispatcher(slowWorker);
        JdbcOutboxDispatcher workerB = dispatcher(fastWorker);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> slowPoll = pool.submit((Callable<Integer>) workerA::pollOnce);
            // 等待 worker-a 认领成功并进入 handler（此时租约 token 已写入数据库）
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            OutboxStateView leasedByA = stateOf(eventId);
            assertThat(leasedByA.state()).isEqualTo(STATE_LEASED);
            assertThat(leasedByA.leaseToken()).isNotNull();
            UUID tokenA = leasedByA.leaseToken();
            assertThat(leasedByA.attempt()).isZero();

            // 模拟 worker-a 执行超过租约：lease_until 过期后 worker-b 回收并接管
            jdbc.update("UPDATE outbox SET lease_until = ? WHERE event_id = ?",
                    utcNow().minusSeconds(5), uuidBytes(eventId));
            assertThat(workerB.pollOnce()).isEqualTo(1);

            OutboxStateView deliveredByB = stateOf(eventId);
            assertThat(deliveredByB.state()).isEqualTo(STATE_DISPATCHED);
            assertThat(deliveredByB.attempt()).isEqualTo(1);
            assertThat(deliveredByB.handlerName()).isEqualTo("worker-b");
            assertThat(deliveredByB.leaseToken()).isNull();

            // worker-a 迟到返回：完成更新带旧 token，影响 0 行，丢弃结果且不得覆盖 worker-b 的终态
            release.countDown();
            assertThat(slowPoll.get(10, TimeUnit.SECONDS)).isEqualTo(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }

        OutboxStateView finalRow = stateOf(eventId);
        assertThat(finalRow.state()).isEqualTo(STATE_DISPATCHED);
        assertThat(finalRow.attempt()).isEqualTo(1);
        assertThat(finalRow.handlerName()).isEqualTo("worker-b");
        assertThat(finalRow.lastError()).isNull();
        // 重复投递由消费者按 eventId 幂等兜底；此处确认两个 worker 都执行过 handler
        assertThat(slowWorker.received).hasSize(1);
        assertThat(fastWorker.received).hasSize(1);
    }

    // ------------------------------------------------------------------
    // 测试辅助
    // ------------------------------------------------------------------

    private JdbcOutboxDispatcher dispatcher(OutboxHandler... handlers) {
        return new JdbcOutboxDispatcher(jdbc,
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)),
                List.of(handlers));
    }

    /** 直写一条到期的 PENDING 事件（payload 为空，rev 与 project/line 随机隔离）。 */
    private UUID insertDueEvent(int attempt) {
        return insertEvent(1L, STATE_PENDING, utcNow().minusSeconds(1), null, attempt);
    }

    private UUID insertEvent(long rev, String state, LocalDateTime nextTry, LocalDateTime leaseUntil, int attempt) {
        UUID eventId = UUID.randomUUID();
        insertOutbox(eventId, ObjectId.newId(), ObjectId.newId(), rev, TYPE_APPLIED, state,
                nextTry, leaseUntil, attempt, null);
        return eventId;
    }

    private void insertOutbox(UUID eventId, ObjectId projectId, ObjectId lineId, long rev, String type,
            String state, LocalDateTime nextTry, LocalDateTime leaseUntil, int attempt, String payloadJson) {
        jdbc.update(INSERT_OUTBOX_ROW, uuidBytes(eventId), projectId.toBytes(), lineId.toBytes(), rev, type,
                state, nextTry, leaseUntil, attempt, payloadJson);
    }

    private void makeDue(UUID eventId) {
        jdbc.update("UPDATE outbox SET next_try = ? WHERE event_id = ?", utcNow().minusSeconds(1), uuidBytes(eventId));
    }

    private void setLeaseToken(UUID eventId, UUID leaseToken) {
        jdbc.update("UPDATE outbox SET lease_token = ? WHERE event_id = ?",
                uuidBytes(leaseToken), uuidBytes(eventId));
    }

    private OutboxStateView stateOf(UUID eventId) {
        return jdbc.queryForObject("SELECT state, attempt, wait_attempt, next_try, lease_until, lease_token,"
                        + " handler_name, last_error FROM outbox WHERE event_id = ?",
                (rs, rowNum) -> new OutboxStateView(rs.getString("state"), rs.getInt("attempt"),
                        rs.getInt("wait_attempt"),
                        rs.getObject("next_try", LocalDateTime.class),
                        rs.getObject("lease_until", LocalDateTime.class),
                        uuidFromBytes(rs.getBytes("lease_token")),
                        rs.getString("handler_name"), rs.getString("last_error")),
                uuidBytes(eventId));
    }

    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    /** UUID 按 BINARY(16) 大端存储，与 ObjectId.toBytes 的字节序一致。 */
    private static byte[] uuidBytes(UUID uuid) {
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }

    private static UUID uuidFromBytes(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        return new UUID(buffer.getLong(), buffer.getLong());
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少环境变量 " + name + "（集成测试需要真实 MySQL 连接）");
        }
        return value;
    }

    /** outbox 行状态的测试视图（含 V6 加固列）。 */
    private record OutboxStateView(String state, int attempt, int waitAttempt, LocalDateTime nextTry,
                                   LocalDateTime leaseUntil, UUID leaseToken, String handlerName, String lastError) {
    }

    /** 记录型 handler：收集收到的消息以核对投递次数与内容，可切换为抛错/阻塞/仅观察模式。 */
    private static final class RecordingHandler implements OutboxHandler {

        private final String type;
        private final String name;
        private final boolean observational;
        private RuntimeException failure;
        private CountDownLatch entered;
        private CountDownLatch release;
        private final List<OutboxMessage> received = new ArrayList<>();

        RecordingHandler(String type, String name, boolean observational) {
            this.type = type;
            this.name = name;
            this.observational = observational;
        }

        void failNextWith(RuntimeException failure) {
            this.failure = failure;
        }

        /** 进入 handle 时先倒数 entered，再等待 release（模拟处理耗时超过租约）。 */
        void blockInside(CountDownLatch entered, CountDownLatch release) {
            this.entered = entered;
            this.release = release;
        }

        @Override
        public String type() {
            return type;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public boolean observational() {
            return observational;
        }

        @Override
        public void handle(OutboxMessage message) {
            received.add(message);
            if (entered != null) {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("等待释放超时");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("handler 被中断", e);
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }
}
