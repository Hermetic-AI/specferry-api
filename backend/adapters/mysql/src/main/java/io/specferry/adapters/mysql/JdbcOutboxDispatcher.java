package io.specferry.adapters.mysql;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.revision.OutboxHandler;
import io.specferry.core.model.revision.OutboxMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * outbox 事务事件投递器（docs/01 §4 配套表 outbox 与 §5「同步协议与恢复」）。
 *
 * <p>版本提交事务内写入的 PENDING 事件由本类按 {@code (state, next_try)} 拉取投递。每次 poll 分两阶段：
 * <ol>
 *   <li><b>认领</b>（单事务）：先把租约过期的 LEASED 行回收为 PENDING（attempt / wait_attempt 不增，
 *       并清空 lease_token），再以 {@code FOR UPDATE SKIP LOCKED} 取一批到期的 PENDING 行，
 *       逐条置 LEASED（租约 60s，生成唯一 leaseToken 写入 lease_token；<b>认领不增加 attempt</b>）；</li>
 *   <li><b>投递</b>（事务提交后逐条执行）：按 type 路由到 {@link OutboxHandler}，依结果推进状态。
 *       所有完成更新都带 {@code WHERE event_id = ? AND state = 'LEASED' AND lease_token = ?}
 *       所有权守卫；影响行数非 1 说明租约已被回收/接管，记录 WARN 并丢弃迟到结果，绝不覆盖新租约。</li>
 * </ol>
 *
 * <p>单条事件的状态机（{@code wait_attempt} 记录等待消费者次数，{@code attempt} 记录真实业务投递尝试次数）：
 * <ul>
 *   <li>无匹配 handler：保持 PENDING，next_try 前推冷却 60s、{@code wait_attempt + 1}、
 *       {@code attempt} 不变并 WARN——等待消费者部署，不消耗业务重试预算、不进 FAILED；</li>
 *   <li>有 handler 且 {@code attempt + 1} 超过 {@code maxAttempts}：置 FAILED（终态，留现场）+ ERROR，
 *       不再调用 handler；</li>
 *   <li>handle 成功：真实业务 handler 置 DISPATCHED（终态），仅观察型 handler
 *       （{@link OutboxHandler#observational()} 为 true）置 OBSERVED（终态，表示仅观察）；</li>
 *   <li>handle 抛异常：回 PENDING，next_try = now + 本次投递序号²×5s（上限 10 分钟），
 *       {@code attempt + 1}，并记录 handler_name 与截断后的 last_error。</li>
 * </ul>
 *
 * <p>处理窗口全程 UTC（{@link LocalDateTime#now(ZoneOffset.UTC)} 写 DATETIME(6)）；SKIP LOCKED 与
 * 租约回收保证多实例并行部署安全（实例崩溃残留的 LEASED 在租约过期后被回收重投）。投递阶段在数据库
 * 事务之外，handler 副作用不受事务保护，由实现方按 eventId 幂等兜底（{@link OutboxHandler} 约定）。
 *
 * <p>载荷列（JSON NULL）为 null 或非 JSON 对象时按「无载荷」投递，消费者按 (projectId, lineId, rev)
 * 回查权威数据。本类不做组件扫描注册，由 {@link SpecFerryOutboxAutoConfiguration} 按 Spring Boot
 * 自动配置装配；SQL 常量为包内可见以便单元测试核对。
 */
public class JdbcOutboxDispatcher {

    private static final Logger log = LoggerFactory.getLogger(JdbcOutboxDispatcher.class);

    /** payload 解析专用；ObjectMapper 无可变状态，可安全复用。 */
    private static final ObjectMapper PAYLOAD_MAPPER = new ObjectMapper();

    /** UUID 的 BINARY(16) 存储字节数，与 ObjectId.toBytes 字节序一致。 */
    private static final int UUID_BYTES = 16;

    /** outbox 状态：待投递。 */
    private static final String STATE_PENDING = "PENDING";

    /** outbox 状态：已租约，投递中（租约过期由下次 poll 回收）。 */
    private static final String STATE_LEASED = "LEASED";

    /** outbox 状态：真实业务投递成功（终态）。 */
    private static final String STATE_DISPATCHED = "DISPATCHED";

    /** outbox 状态：仅观察型 handler 成功（终态，表示仅观察，不代表业务副作用完成）。 */
    private static final String STATE_OBSERVED = "OBSERVED";

    /** outbox 状态：投递失败终态，保留现场待人工处理。 */
    private static final String STATE_FAILED = "FAILED";

    /** 租约时长（秒）：认领后的处理窗口，过期回收重投。 */
    static final long LEASE_SECONDS = 60L;

    /** 无匹配 handler 时的冷却时长（秒）：前推 next_try 避免热循环。 */
    static final long HANDLER_MISSING_COOLDOWN_SECONDS = 60L;

    /** 重试退避基数（秒）：next_try = now + attempt² × 该值。 */
    static final long BACKOFF_BASE_SECONDS = 5L;

    /** 重试退避上限（秒）：10 分钟。 */
    static final long BACKOFF_MAX_SECONDS = 600L;

    /** 默认单批认领条数。 */
    static final int DEFAULT_BATCH_SIZE = 20;

    /** 默认最大业务投递尝试次数，超过即置 FAILED。 */
    static final int DEFAULT_MAX_ATTEMPTS = 10;

    /** handler_name 列长度上限（VARCHAR(128)）。 */
    static final int MAX_HANDLER_NAME_CHARS = 128;

    /** last_error 列长度上限（VARCHAR(255)）。 */
    static final int MAX_LAST_ERROR_CHARS = 255;

    /** 回收过期租约：LEASED 且 lease_until 已过 → PENDING，并清空 lease_token（attempt 不增）。 */
    static final String SQL_RECYCLE_EXPIRED_LEASES =
            "UPDATE outbox SET state = '" + STATE_PENDING + "', lease_until = NULL, lease_token = NULL"
                    + " WHERE state = '" + STATE_LEASED + "' AND lease_until <= ?";

    /**
     * 认领一批到期事件：命中 {@code (state, next_try)} 索引，{@code FOR UPDATE SKIP LOCKED}
     * 允许多实例并行 poll 互不阻塞；返回当前已持久化的 attempt / wait_attempt（认领不增加 attempt）。
     */
    static final String SQL_CLAIM_BATCH =
            "SELECT event_id, project_id, line_id, rev, type, attempt, wait_attempt, payload FROM outbox"
                    + " WHERE state = '" + STATE_PENDING + "' AND next_try <= ?"
                    + " ORDER BY next_try LIMIT ? FOR UPDATE SKIP LOCKED";

    /** 认领：置 LEASED、续租约并写入本次认领生成的唯一 lease_token（attempt 不增）。 */
    static final String SQL_LEASE_ROW =
            "UPDATE outbox SET state = '" + STATE_LEASED + "', lease_until = ?, lease_token = ?"
                    + " WHERE event_id = ? AND state = '" + STATE_PENDING + "'";

    /** 所有完成更新的租约所有权守卫：仅当前 LEASED 且 lease_token 匹配的租约持有者可写结果。 */
    private static final String LEASE_OWNER_GUARD =
            " WHERE event_id = ? AND state = '" + STATE_LEASED + "' AND lease_token = ?";

    /** 真实业务投递成功：终态 DISPATCHED，attempt 加一，记录 handler_name。 */
    static final String SQL_MARK_DISPATCHED =
            "UPDATE outbox SET state = '" + STATE_DISPATCHED + "', lease_until = NULL, lease_token = NULL,"
                    + " attempt = attempt + 1, handler_name = ?, last_error = NULL" + LEASE_OWNER_GUARD;

    /** 仅观察型 handler 成功：终态 OBSERVED，attempt 加一，记录 handler_name。 */
    static final String SQL_MARK_OBSERVED =
            "UPDATE outbox SET state = '" + STATE_OBSERVED + "', lease_until = NULL, lease_token = NULL,"
                    + " attempt = attempt + 1, handler_name = ?, last_error = NULL" + LEASE_OWNER_GUARD;

    /** 无匹配 handler 冷却等待：回 PENDING、wait_attempt 加一、attempt 不变、清空租约与错误。 */
    static final String SQL_MARK_RETRY_WAIT =
            "UPDATE outbox SET state = '" + STATE_PENDING + "', lease_until = NULL, lease_token = NULL,"
                    + " next_try = ?, wait_attempt = wait_attempt + 1, handler_name = NULL, last_error = NULL"
                    + LEASE_OWNER_GUARD;

    /** 业务投递失败重试：回 PENDING、attempt 加一、前推 next_try，记录 handler_name 与 last_error。 */
    static final String SQL_MARK_RETRY_FAILED =
            "UPDATE outbox SET state = '" + STATE_PENDING + "', lease_until = NULL, lease_token = NULL,"
                    + " next_try = ?, attempt = attempt + 1, handler_name = ?, last_error = ?" + LEASE_OWNER_GUARD;

    /** 超过重试上限：终态 FAILED，attempt 加一，保留 handler_name / last_error 现场。 */
    static final String SQL_MARK_FAILED =
            "UPDATE outbox SET state = '" + STATE_FAILED + "', lease_until = NULL, lease_token = NULL,"
                    + " attempt = attempt + 1, handler_name = ?, last_error = ?" + LEASE_OWNER_GUARD;

    private final JdbcTemplate jdbcTemplate;

    private final TransactionTemplate transactions;

    /** handler 注册表，按注册顺序匹配 type；不可变。 */
    private final List<OutboxHandler> handlers;

    private final int batchSize;

    private final int maxAttempts;

    /** 以默认批次（{@value #DEFAULT_BATCH_SIZE}）与默认尝试上限（{@value #DEFAULT_MAX_ATTEMPTS}）构造。 */
    public JdbcOutboxDispatcher(JdbcTemplate jdbcTemplate, TransactionTemplate transactions,
            List<OutboxHandler> handlers) {
        this(jdbcTemplate, transactions, handlers, DEFAULT_BATCH_SIZE, DEFAULT_MAX_ATTEMPTS);
    }

    /**
     * 构造投递器。
     *
     * @param handlers    handler 注册表，可为 null（视为无 handler，所有事件保持 PENDING 冷却等待）
     * @param batchSize   单批认领条数，必须为正数
     * @param maxAttempts 最大业务投递尝试次数（attempt + 1 超过即终态 FAILED），必须为正数
     * @throws IllegalArgumentException batchSize / maxAttempts 非正数
     */
    public JdbcOutboxDispatcher(JdbcTemplate jdbcTemplate, TransactionTemplate transactions,
            List<OutboxHandler> handlers, int batchSize, int maxAttempts) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.transactions = Objects.requireNonNull(transactions, "transactions must not be null");
        this.handlers = handlers == null ? List.of() : List.copyOf(handlers);
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize 必须为正数: " + batchSize);
        }
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("maxAttempts 必须为正数: " + maxAttempts);
        }
        this.batchSize = batchSize;
        this.maxAttempts = maxAttempts;
    }

    /**
     * 调度入口：按 {@code specferry.outbox.poll-delay-ms}（默认 2000ms）固定延迟轮询。
     * 数据库不可用等异常交由调度器错误处理器记录，调度与下一轮轮询不受影响。
     */
    @Scheduled(fixedDelayString = "${specferry.outbox.poll-delay-ms:2000}")
    public void poll() {
        pollOnce();
    }

    /**
     * 单次轮询：认领与租约在一个事务内完成，事务提交后逐条投递（handler 执行不占用 DB 事务）。
     *
     * @return 本次认领并处理的事件条数
     */
    public int pollOnce() {
        List<ClaimedRow> batch = transactions.execute(status -> claimBatch());
        if (batch == null || batch.isEmpty()) {
            return 0;
        }
        log.debug("outbox 认领 {} 条待投递事件", batch.size());
        for (ClaimedRow row : batch) {
            dispatchRow(row);
        }
        return batch.size();
    }

    /** 认领阶段（单事务）：回收过期租约 → 锁定并拉取到期批次 → 逐条置 LEASED 并生成唯一 leaseToken。 */
    private List<ClaimedRow> claimBatch() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbcTemplate.update(SQL_RECYCLE_EXPIRED_LEASES, now);
        List<ClaimedRow> selected = jdbcTemplate.query(SQL_CLAIM_BATCH, JdbcOutboxDispatcher::mapRow, now, batchSize);
        if (selected.isEmpty()) {
            return List.of();
        }
        LocalDateTime leaseUntil = now.plusSeconds(LEASE_SECONDS);
        List<ClaimedRow> leased = new ArrayList<>(selected.size());
        for (ClaimedRow row : selected) {
            // 每次认领生成唯一 leaseToken：租约被回收重认领后旧 token 的迟到结果无法通过所有权守卫
            UUID leaseToken = UUID.randomUUID();
            jdbcTemplate.update(SQL_LEASE_ROW, leaseUntil, uuidBytes(leaseToken), uuidBytes(row.eventId()));
            leased.add(row.withLeaseToken(leaseToken));
        }
        return leased;
    }

    /** 投递阶段（事务外逐条）：按状态机决策落库；handler 副作用由实现方按 eventId 幂等兜底。 */
    private void dispatchRow(ClaimedRow row) {
        DispatchOutcome outcome = decide(row, handlerFor(row.type()));
        byte[] eventId = uuidBytes(row.eventId());
        byte[] leaseToken = uuidBytes(row.leaseToken());
        switch (outcome.action()) {
            case MARK_DISPATCHED -> {
                int updated = jdbcTemplate.update(SQL_MARK_DISPATCHED, outcome.handlerName(), eventId, leaseToken);
                if (updated == 1) {
                    log.debug("outbox 事件已投递（DISPATCHED）：eventId={}, type={}, rev={}, handler={}",
                            row.eventId(), row.type(), row.rev(), outcome.handlerName());
                } else {
                    warnStaleLease(row, "DISPATCHED", updated);
                }
            }
            case MARK_OBSERVED -> {
                int updated = jdbcTemplate.update(SQL_MARK_OBSERVED, outcome.handlerName(), eventId, leaseToken);
                if (updated == 1) {
                    log.debug("outbox 事件仅观察完成（OBSERVED）：eventId={}, type={}, rev={}, handler={}",
                            row.eventId(), row.type(), row.rev(), outcome.handlerName());
                } else {
                    warnStaleLease(row, "OBSERVED", updated);
                }
            }
            case MARK_RETRY -> {
                LocalDateTime nextTry = LocalDateTime.now(ZoneOffset.UTC).plusSeconds(outcome.retryDelaySeconds());
                if (outcome.waitingForHandler()) {
                    int updated = jdbcTemplate.update(SQL_MARK_RETRY_WAIT, nextTry, eventId, leaseToken);
                    if (updated == 1) {
                        log.warn("outbox 事件暂无 handler，等待消费者上线（waitAttempt={}，attempt 不变）："
                                        + "eventId={}, type={}, 冷却 {}s",
                                row.waitAttempt() + 1, row.eventId(), row.type(), outcome.retryDelaySeconds());
                    } else {
                        warnStaleLease(row, "WAIT_RETRY", updated);
                    }
                } else {
                    int updated = jdbcTemplate.update(SQL_MARK_RETRY_FAILED, nextTry, outcome.handlerName(),
                            outcome.lastError(), eventId, leaseToken);
                    if (updated == 1) {
                        log.warn("outbox 事件投递失败，{}s 后重试（deliveryAttempt={}）：eventId={}, type={}, handler={}, error={}",
                                outcome.retryDelaySeconds(), row.attempt() + 1, row.eventId(), row.type(),
                                outcome.handlerName(), outcome.lastError(), outcome.failure());
                    } else {
                        warnStaleLease(row, "RETRY", updated);
                    }
                }
            }
            case MARK_FAILED -> {
                int updated = jdbcTemplate.update(SQL_MARK_FAILED, outcome.handlerName(), outcome.lastError(),
                        eventId, leaseToken);
                if (updated == 1) {
                    log.error("outbox 事件超过最大尝试次数 {}，置 FAILED 留待人工处理：eventId={}, type={}, rev={}, handler={}",
                            maxAttempts, row.eventId(), row.type(), row.rev(), outcome.handlerName());
                } else {
                    warnStaleLease(row, "FAILED", updated);
                }
            }
        }
    }

    /** 完成更新影响行数非 1：租约已失效（被回收或已被新 worker 接管），记录 WARN 并丢弃迟到结果。 */
    private static void warnStaleLease(ClaimedRow row, String action, int updated) {
        log.warn("outbox 租约已失效，丢弃迟到结果（affected={}）：action={}, eventId={}, type={}, leaseToken={}",
                updated, action, row.eventId(), row.type(), row.leaseToken());
    }

    /**
     * 单条已认领事件的状态机决策（纯函数：只依据行与 handler 行为，不落库、不读时钟，便于单元测试）。
     *
     * <p>{@code handler} 为按 type 查找的结果，可为 null；{@code row.attempt()} 为认领时的已持久化业务
     * 投递次数，本次真实投递序号为 {@code attempt + 1}。决策顺序：无 handler → 冷却等待
     * （不消耗业务重试预算、{@code attempt} 不变、不进 FAILED）；有 handler 且 {@code attempt + 1}
     * 超过 {@code maxAttempts} → 终态 FAILED（不再调用 handler）；handle 成功 → 真实业务 handler
     * 置 DISPATCHED、仅观察型 handler 置 OBSERVED；handle 抛异常 → 按本次投递序号²×5s 指数退避回 PENDING。
     */
    DispatchOutcome decide(ClaimedRow row, OutboxHandler handler) {
        if (handler == null) {
            return DispatchOutcome.waitForHandler(HANDLER_MISSING_COOLDOWN_SECONDS);
        }
        String handlerName = handlerName(handler);
        int deliveryAttempt = row.attempt() + 1;
        if (deliveryAttempt > maxAttempts) {
            return DispatchOutcome.fail(handlerName,
                    "业务投递次数超过上限 " + maxAttempts + "（本次序号 " + deliveryAttempt + "）");
        }
        try {
            handler.handle(toMessage(row));
            return handler.observational()
                    ? DispatchOutcome.observed(handlerName)
                    : DispatchOutcome.dispatch(handlerName);
        } catch (Exception e) {
            return DispatchOutcome.retry(backoffSeconds(deliveryAttempt), e, handlerName, summarizeError(e));
        }
    }

    /** handler 名称：取 {@link OutboxHandler#name()}，null/空白时退回实现类名，并按列宽截断。 */
    private static String handlerName(OutboxHandler handler) {
        String name = handler.name();
        if (name == null || name.isBlank()) {
            name = handler.getClass().getName();
        }
        return truncate(name.strip(), MAX_HANDLER_NAME_CHARS);
    }

    /** 失败摘要：类名 + 消息，单行化并按 last_error 列宽截断。 */
    private static String summarizeError(Throwable failure) {
        String message = failure.getMessage();
        String summary = failure.getClass().getSimpleName()
                + (message == null || message.isBlank() ? "" : ": " + message);
        summary = summary.replace('\r', ' ').replace('\n', ' ').strip();
        return truncate(summary, MAX_LAST_ERROR_CHARS);
    }

    private static String truncate(String value, int maxChars) {
        if (value.length() <= maxChars) {
            return value;
        }
        return value.substring(0, maxChars - 1) + "…";
    }

    /** 同类型注册多个 handler 时按注册顺序取第一个；handler.type() 为 null 视为不匹配。 */
    private OutboxHandler handlerFor(String type) {
        for (OutboxHandler handler : handlers) {
            if (type.equals(handler.type())) {
                return handler;
            }
        }
        return null;
    }

    private static OutboxMessage toMessage(ClaimedRow row) {
        return new OutboxMessage(row.eventId(), row.projectId(), row.lineId(), row.rev(), row.type(), row.payload());
    }

    /** 指数退避：本次投递序号²×5s 封顶 10 分钟；先封顶平方再乘基数，避免大 attempt 溢出。 */
    private static long backoffSeconds(int deliveryAttempt) {
        long cappedSquares = Math.min((long) deliveryAttempt * deliveryAttempt,
                BACKOFF_MAX_SECONDS / BACKOFF_BASE_SECONDS);
        return cappedSquares * BACKOFF_BASE_SECONDS;
    }

    /** SELECT 列 → 行对象；attempt / wait_attempt 为认领时的已持久化值（认领不增 attempt）。 */
    private static ClaimedRow mapRow(ResultSet rs, int rowNum) throws SQLException {
        UUID eventId = uuidFromBytes(rs.getBytes("event_id"));
        return new ClaimedRow(eventId,
                ObjectId.fromBytes(rs.getBytes("project_id")),
                ObjectId.fromBytes(rs.getBytes("line_id")),
                rs.getLong("rev"),
                rs.getString("type"),
                rs.getInt("attempt"),
                rs.getInt("wait_attempt"),
                null,
                payloadOf(rs.getString("payload"), eventId));
    }

    /**
     * payload 列 → {@link ObjectNode}：SQL NULL / 空白 → null；JSON 对象 → 原样；
     * 非对象或非法 JSON → 按「无载荷」投递并 WARN（事件本体仍投递，消费者按 rev 回查权威数据）。
     */
    private static ObjectNode payloadOf(String raw, UUID eventId) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode node = PAYLOAD_MAPPER.readTree(raw);
            if (node instanceof ObjectNode object) {
                return object;
            }
            log.warn("outbox payload 非 JSON 对象，按无载荷投递：eventId={}", eventId);
            return null;
        } catch (JsonProcessingException e) {
            log.warn("outbox payload 非法 JSON，按无载荷投递：eventId={}", eventId, e);
            return null;
        }
    }

    /** UUID → BINARY(16) 大端字节，与 ObjectId.toBytes 字节序一致。 */
    private static byte[] uuidBytes(UUID uuid) {
        return ByteBuffer.allocate(UUID_BYTES)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }

    private static UUID uuidFromBytes(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(Objects.requireNonNull(bytes, "bytes must not be null"))
                .order(ByteOrder.BIG_ENDIAN);
        return new UUID(buffer.getLong(), buffer.getLong());
    }

    /**
     * 认领批次的行对象，与 {@link #SQL_CLAIM_BATCH} 的列对应；{@code attempt} / {@code waitAttempt}
     * 为认领时已持久化的值，{@code leaseToken} 在认领写入 lease_token 后由 {@link #withLeaseToken} 补全。
     */
    record ClaimedRow(UUID eventId, ObjectId projectId, ObjectId lineId, long rev, String type,
                      int attempt, int waitAttempt, UUID leaseToken, ObjectNode payload) {

        /** 返回带本次认领 leaseToken 的副本（SELECT 阶段尚未生成 token）。 */
        ClaimedRow withLeaseToken(UUID token) {
            return new ClaimedRow(eventId, projectId, lineId, rev, type, attempt, waitAttempt, token, payload);
        }
    }

    /** 单条事件的落库动作。 */
    enum Action {
        /** 置 DISPATCHED（真实业务投递成功终态）。 */
        MARK_DISPATCHED,
        /** 置 OBSERVED（仅观察型 handler 成功终态）。 */
        MARK_OBSERVED,
        /** 回 PENDING 并前推 next_try（无 handler 冷却等待或业务失败退避重试）。 */
        MARK_RETRY,
        /** 置 FAILED（终态留现场）。 */
        MARK_FAILED
    }

    /**
     * 单条事件的投递决策：落库动作 + 重试延迟 + 失败原因 + handler 名称 + 失败摘要。
     * {@code action == MARK_RETRY && failure == null} 表示无匹配 handler 的等待冷却（attempt 不增）。
     */
    record DispatchOutcome(Action action, long retryDelaySeconds, Exception failure,
                           String handlerName, String lastError) {

        static DispatchOutcome dispatch(String handlerName) {
            return new DispatchOutcome(Action.MARK_DISPATCHED, 0L, null, handlerName, null);
        }

        static DispatchOutcome observed(String handlerName) {
            return new DispatchOutcome(Action.MARK_OBSERVED, 0L, null, handlerName, null);
        }

        static DispatchOutcome waitForHandler(long delaySeconds) {
            return new DispatchOutcome(Action.MARK_RETRY, delaySeconds, null, null, null);
        }

        static DispatchOutcome retry(long delaySeconds, Exception failure, String handlerName, String lastError) {
            return new DispatchOutcome(Action.MARK_RETRY, delaySeconds, failure, handlerName, lastError);
        }

        static DispatchOutcome fail(String handlerName, String lastError) {
            return new DispatchOutcome(Action.MARK_FAILED, 0L, null, handlerName, lastError);
        }

        /** 是否处于「无匹配 handler 等待冷却」：不消耗业务重试预算、attempt 不变。 */
        boolean waitingForHandler() {
            return action == Action.MARK_RETRY && failure == null;
        }
    }
}
