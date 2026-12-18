package io.specferry.adapters.mysql;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.revision.OutboxHandler;
import io.specferry.core.model.revision.OutboxMessage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link JdbcOutboxDispatcher} 单元测试（默认分层 A）：验证「批次处理」状态机决策纯函数、
 * wait_attempt 与 attempt 分离、leaseToken 所有权守卫与单次 poll 的 SQL 次数；
 * Mockito 只用于核对 SQL 调用，不起数据库、不起 Spring。
 */
class JdbcOutboxDispatcherTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String TYPE_APPLIED = "change.applied";
    private static final long REV = 7L;

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);

    private final JdbcOutboxDispatcher dispatcher = new JdbcOutboxDispatcher(jdbc, directTransactions(),
            List.of(), JdbcOutboxDispatcher.DEFAULT_BATCH_SIZE, JdbcOutboxDispatcher.DEFAULT_MAX_ATTEMPTS);

    // ------------------------------------------------------------------
    // 状态机决策（纯函数）：wait_attempt 与 attempt 分离
    // ------------------------------------------------------------------

    @Test
    void missingHandlerKeepsPendingWithCooldownAndDoesNotTouchAttempt() {
        JdbcOutboxDispatcher.DispatchOutcome outcome =
                dispatcher.decide(row(TYPE_APPLIED, 5, 99), null);

        assertThat(outcome.action()).isEqualTo(JdbcOutboxDispatcher.Action.MARK_RETRY);
        assertThat(outcome.waitingForHandler()).isTrue();
        assertThat(outcome.retryDelaySeconds()).isEqualTo(JdbcOutboxDispatcher.HANDLER_MISSING_COOLDOWN_SECONDS);
        assertThat(outcome.failure()).isNull();
        assertThat(outcome.handlerName()).isNull();
    }

    @Test
    void missingHandlerNeverFailsEvenFarBeyondMaxAttempts() {
        // 消费者未部署不是事件本身的失败：只冷却等待，不烧重试预算、attempt 不变、不进 FAILED
        JdbcOutboxDispatcher.DispatchOutcome outcome =
                dispatcher.decide(row(TYPE_APPLIED, JdbcOutboxDispatcher.DEFAULT_MAX_ATTEMPTS * 10, 1000), null);

        assertThat(outcome.action()).isEqualTo(JdbcOutboxDispatcher.Action.MARK_RETRY);
        assertThat(outcome.waitingForHandler()).isTrue();
        assertThat(outcome.retryDelaySeconds()).isEqualTo(JdbcOutboxDispatcher.HANDLER_MISSING_COOLDOWN_SECONDS);
    }

    @Test
    void successfulHandleMarksDispatchedAndDeliversPortMessage() {
        OutboxHandler handler = handlerOfType(TYPE_APPLIED);
        ObjectNode payload = MAPPER.createObjectNode().put("origin", "unit");
        JdbcOutboxDispatcher.ClaimedRow row = row(TYPE_APPLIED, 0, 0, payload);

        JdbcOutboxDispatcher.DispatchOutcome outcome = dispatcher.decide(row, handler);

        assertThat(outcome.action()).isEqualTo(JdbcOutboxDispatcher.Action.MARK_DISPATCHED);
        assertThat(outcome.handlerName()).isNotBlank();
        ArgumentCaptor<OutboxMessage> captor = ArgumentCaptor.forClass(OutboxMessage.class);
        verify(handler).handle(captor.capture());
        OutboxMessage message = captor.getValue();
        assertThat(message.eventId()).isEqualTo(row.eventId());
        assertThat(message.projectId()).isEqualTo(row.projectId());
        assertThat(message.lineId()).isEqualTo(row.lineId());
        assertThat(message.rev()).isEqualTo(REV);
        assertThat(message.type()).isEqualTo(TYPE_APPLIED);
        assertThat(message.payload()).isSameAs(payload);
    }

    @Test
    void observationalHandlerSuccessMarksObservedInsteadOfDispatched() {
        // 仅观察型 handler（如默认 LogOutboxHandler）成功置 OBSERVED 终态，不冒充业务已投递
        OutboxHandler handler = handlerOfType(TYPE_APPLIED);
        when(handler.observational()).thenReturn(true);

        JdbcOutboxDispatcher.DispatchOutcome outcome = dispatcher.decide(row(TYPE_APPLIED, 0, 0), handler);

        assertThat(outcome.action()).isEqualTo(JdbcOutboxDispatcher.Action.MARK_OBSERVED);
        assertThat(outcome.handlerName()).isNotBlank();
        verify(handler).handle(any());
    }

    @Test
    void defaultHandlerNameIsClassNameAndObservationalDefaultsFalse() {
        OutboxHandler plain = new OutboxHandler() {
            @Override
            public String type() {
                return TYPE_APPLIED;
            }

            @Override
            public void handle(OutboxMessage message) {
                // 无副作用
            }
        };
        assertThat(plain.name()).isEqualTo(plain.getClass().getName());
        assertThat(plain.observational()).isFalse();

        LogOutboxHandler logHandler = new LogOutboxHandler();
        assertThat(logHandler.name()).isEqualTo("log");
        assertThat(logHandler.observational()).isTrue();
        assertThat(logHandler.type()).isEqualTo(LogOutboxHandler.TYPE);
    }

    @Test
    void failedHandleSchedulesSquaredBackoffAndRecordsErrorSummary() {
        // 认领时 attempt=2，本次业务投递序号为 3 → 3²×5s = 45s
        IllegalStateException boom = new IllegalStateException("git down");
        OutboxHandler handler = failingHandlerOfType(TYPE_APPLIED, boom);

        JdbcOutboxDispatcher.DispatchOutcome outcome = dispatcher.decide(row(TYPE_APPLIED, 2, 0), handler);

        assertThat(outcome.action()).isEqualTo(JdbcOutboxDispatcher.Action.MARK_RETRY);
        assertThat(outcome.waitingForHandler()).isFalse();
        assertThat(outcome.retryDelaySeconds()).isEqualTo(45L);
        assertThat(outcome.failure()).isSameAs(boom);
        assertThat(outcome.handlerName()).isNotBlank();
        assertThat(outcome.lastError()).contains("IllegalStateException").contains("git down");
    }

    @Test
    void lastErrorIsTruncatedToColumnWidth() {
        OutboxHandler handler = failingHandlerOfType(TYPE_APPLIED,
                new IllegalStateException("x".repeat(JdbcOutboxDispatcher.MAX_LAST_ERROR_CHARS * 3)));

        JdbcOutboxDispatcher.DispatchOutcome outcome = dispatcher.decide(row(TYPE_APPLIED, 0, 0), handler);

        assertThat(outcome.lastError()).hasSize(JdbcOutboxDispatcher.MAX_LAST_ERROR_CHARS);
        assertThat(outcome.lastError()).endsWith("…");
    }

    @Test
    void backoffIsCappedAtTenMinutes() {
        // 认领时 attempt=87 → 本次投递序号 88，88² 远超上限，封顶 600s；提高尝试上限使该次仍在预算内
        JdbcOutboxDispatcher lenient = new JdbcOutboxDispatcher(jdbc, directTransactions(), List.of(),
                JdbcOutboxDispatcher.DEFAULT_BATCH_SIZE, 100);
        OutboxHandler handler = failingHandlerOfType(TYPE_APPLIED, new IllegalStateException("boom"));

        JdbcOutboxDispatcher.DispatchOutcome outcome = lenient.decide(row(TYPE_APPLIED, 87, 0), handler);

        assertThat(outcome.action()).isEqualTo(JdbcOutboxDispatcher.Action.MARK_RETRY);
        assertThat(outcome.retryDelaySeconds()).isEqualTo(JdbcOutboxDispatcher.BACKOFF_MAX_SECONDS);
    }

    @Test
    void failureAtLastBudgetAttemptStillRetries() {
        // 认领时 attempt=9，本次投递序号 10 恰好等于上限仍在预算内：10²×5s = 500s，下一轮才超限
        OutboxHandler handler = failingHandlerOfType(TYPE_APPLIED, new IllegalStateException("boom"));

        JdbcOutboxDispatcher.DispatchOutcome outcome =
                dispatcher.decide(row(TYPE_APPLIED, JdbcOutboxDispatcher.DEFAULT_MAX_ATTEMPTS - 1, 0), handler);

        assertThat(outcome.action()).isEqualTo(JdbcOutboxDispatcher.Action.MARK_RETRY);
        assertThat(outcome.retryDelaySeconds()).isEqualTo(500L);
    }

    @Test
    void attemptBeyondMaxFailsWithoutCallingHandler() {
        // 认领时 attempt=10，本次投递序号 11 超过上限：终态 FAILED，不再调用 handler（避免无谓副作用）
        OutboxHandler handler = handlerOfType(TYPE_APPLIED);

        JdbcOutboxDispatcher.DispatchOutcome outcome =
                dispatcher.decide(row(TYPE_APPLIED, JdbcOutboxDispatcher.DEFAULT_MAX_ATTEMPTS, 0), handler);

        assertThat(outcome.action()).isEqualTo(JdbcOutboxDispatcher.Action.MARK_FAILED);
        assertThat(outcome.failure()).isNull();
        assertThat(outcome.handlerName()).isNotBlank();
        assertThat(outcome.lastError()).contains(String.valueOf(JdbcOutboxDispatcher.DEFAULT_MAX_ATTEMPTS));
        verify(handler, never()).handle(any());
    }

    // ------------------------------------------------------------------
    // SQL 契约：所有权守卫、wait_attempt 与 attempt 分离
    // ------------------------------------------------------------------

    @Test
    void completionSqlsAllGuardLeasedStateAndLeaseToken() {
        List<String> guarded = List.of(
                JdbcOutboxDispatcher.SQL_MARK_DISPATCHED,
                JdbcOutboxDispatcher.SQL_MARK_OBSERVED,
                JdbcOutboxDispatcher.SQL_MARK_RETRY_WAIT,
                JdbcOutboxDispatcher.SQL_MARK_RETRY_FAILED,
                JdbcOutboxDispatcher.SQL_MARK_FAILED);
        for (String sql : guarded) {
            assertThat(sql).contains("state = 'LEASED'").contains("lease_token = ?").contains("event_id = ?");
            assertThat(sql).contains("lease_token = NULL");
        }
        // 无 handler 等待只加 wait_attempt，不动 attempt
        assertThat(JdbcOutboxDispatcher.SQL_MARK_RETRY_WAIT).contains("wait_attempt = wait_attempt + 1");
        assertThat(JdbcOutboxDispatcher.SQL_MARK_RETRY_WAIT).doesNotContain("attempt = attempt + 1");
        // 真实业务投递才加 attempt
        assertThat(JdbcOutboxDispatcher.SQL_MARK_DISPATCHED).contains("attempt = attempt + 1");
        assertThat(JdbcOutboxDispatcher.SQL_MARK_OBSERVED).contains("attempt = attempt + 1");
        assertThat(JdbcOutboxDispatcher.SQL_MARK_RETRY_FAILED).contains("attempt = attempt + 1");
        assertThat(JdbcOutboxDispatcher.SQL_MARK_FAILED).contains("attempt = attempt + 1");
        // 认领本身不增加 attempt，并写入 lease_token；过期回收清空 lease_token
        assertThat(JdbcOutboxDispatcher.SQL_CLAIM_BATCH).doesNotContain("attempt + 1");
        assertThat(JdbcOutboxDispatcher.SQL_LEASE_ROW).contains("lease_token = ?").doesNotContain("attempt");
        assertThat(JdbcOutboxDispatcher.SQL_RECYCLE_EXPIRED_LEASES).contains("lease_token = NULL");
    }

    // ------------------------------------------------------------------
    // 单次 poll 的 SQL 次数与 leaseToken 传递
    // ------------------------------------------------------------------

    @Test
    @SuppressWarnings("unchecked")
    void pollOnceClaimsThenDispatchesWithExactSqlCounts() {
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(row(TYPE_APPLIED, 0, 0)));
        OutboxHandler handler = handlerOfType(TYPE_APPLIED);
        JdbcOutboxDispatcher dispatching = new JdbcOutboxDispatcher(jdbc, directTransactions(),
                List.of(handler), JdbcOutboxDispatcher.DEFAULT_BATCH_SIZE, JdbcOutboxDispatcher.DEFAULT_MAX_ATTEMPTS);

        assertThat(dispatching.pollOnce()).isEqualTo(1);

        // 单事务认领（回收 + 拉取 + 租约）+ 事务外按行落状态，SQL 次数固定
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc, times(3)).update(sql.capture(), any(Object[].class));
        assertThat(sql.getAllValues()).containsExactly(
                JdbcOutboxDispatcher.SQL_RECYCLE_EXPIRED_LEASES,
                JdbcOutboxDispatcher.SQL_LEASE_ROW,
                JdbcOutboxDispatcher.SQL_MARK_DISPATCHED);
        verify(jdbc, times(1)).query(anyString(), any(RowMapper.class), any(Object[].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void claimGeneratesUniqueLeaseTokenAndCompletionUsesSameToken() {
        JdbcOutboxDispatcher.ClaimedRow first = row(TYPE_APPLIED, 0, 0);
        JdbcOutboxDispatcher.ClaimedRow second = row(TYPE_APPLIED, 0, 0);
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(first, second));
        OutboxHandler handler = handlerOfType(TYPE_APPLIED);
        JdbcOutboxDispatcher dispatching = new JdbcOutboxDispatcher(jdbc, directTransactions(),
                List.of(handler), JdbcOutboxDispatcher.DEFAULT_BATCH_SIZE, JdbcOutboxDispatcher.DEFAULT_MAX_ATTEMPTS);

        assertThat(dispatching.pollOnce()).isEqualTo(2);

        // 更新顺序：回收 + 租约1 + 租约2 + 完成1 + 完成2
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc, times(5)).update(anyString(), args.capture());
        List<Object[]> updates = args.getAllValues();

        byte[] leaseToken1 = (byte[]) updates.get(1)[1];
        byte[] leaseToken2 = (byte[]) updates.get(2)[1];
        assertThat(leaseToken1).hasSize(16);
        assertThat(leaseToken2).hasSize(16);
        assertThat(leaseToken1).isNotEqualTo(leaseToken2);

        // 完成更新参数：handlerName, eventId, leaseToken，且与各自认领写入的 token 一致
        Object[] completion1 = updates.get(3);
        Object[] completion2 = updates.get(4);
        assertThat((byte[]) completion1[1]).isEqualTo(uuidBytes(first.eventId()));
        assertThat((byte[]) completion1[2]).isEqualTo(leaseToken1);
        assertThat((byte[]) completion2[2]).isEqualTo(leaseToken2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void pollOnceWithoutDueRowsOnlyRecyclesAndSelects() {
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());

        assertThat(dispatcher.pollOnce()).isZero();

        // 无到期事件：仅回收过期租约与一次拉取，不产生租约 / 状态更新
        verify(jdbc, times(1)).update(anyString(), any(Object[].class));
        verify(jdbc, times(1)).query(anyString(), any(RowMapper.class), any(Object[].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void missingHandlerPollUsesWaitRetrySqlAndKeepsAttempt() {
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(row(TYPE_APPLIED, 4, 2)));

        assertThat(dispatcher.pollOnce()).isEqualTo(1);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc, times(3)).update(sql.capture(), any(Object[].class));
        assertThat(sql.getAllValues()).containsExactly(
                JdbcOutboxDispatcher.SQL_RECYCLE_EXPIRED_LEASES,
                JdbcOutboxDispatcher.SQL_LEASE_ROW,
                JdbcOutboxDispatcher.SQL_MARK_RETRY_WAIT);
    }

    @Test
    @SuppressWarnings("unchecked")
    void staleLeaseCompletionUpdateZeroIsDiscardedWithoutOverwrite() {
        // 完成更新影响行数 0（租约已被回收/接管）：不抛异常、不再做任何补偿更新，迟到结果直接丢弃
        JdbcOutboxDispatcher.ClaimedRow row = row(TYPE_APPLIED, 0, 0);
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of(row));
        // JdbcTemplate.update 默认返回 0，模拟租约已失效（WHERE state='LEASED' AND lease_token=? 未命中）
        OutboxHandler handler = handlerOfType(TYPE_APPLIED);
        JdbcOutboxDispatcher dispatching = new JdbcOutboxDispatcher(jdbc, directTransactions(),
                List.of(handler), JdbcOutboxDispatcher.DEFAULT_BATCH_SIZE, JdbcOutboxDispatcher.DEFAULT_MAX_ATTEMPTS);

        assertThat(dispatching.pollOnce()).isEqualTo(1);

        verify(jdbc, times(1)).update(
                org.mockito.ArgumentMatchers.eq(JdbcOutboxDispatcher.SQL_MARK_DISPATCHED), any(Object[].class));
    }

    // ------------------------------------------------------------------
    // 测试辅助
    // ------------------------------------------------------------------

    /** 不经真实事务管理器，直接执行回调：单元测试只关心 SQL 次数与决策。 */
    private static TransactionTemplate directTransactions() {
        return new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                return action.doInTransaction(null);
            }
        };
    }

    private static JdbcOutboxDispatcher.ClaimedRow row(String type, int attempt, int waitAttempt) {
        return row(type, attempt, waitAttempt, null);
    }

    private static JdbcOutboxDispatcher.ClaimedRow row(String type, int attempt, int waitAttempt, ObjectNode payload) {
        return new JdbcOutboxDispatcher.ClaimedRow(UUID.randomUUID(), ObjectId.newId(), ObjectId.newId(),
                REV, type, attempt, waitAttempt, UUID.randomUUID(), payload);
    }

    private static OutboxHandler handlerOfType(String type) {
        OutboxHandler handler = mock(OutboxHandler.class);
        when(handler.type()).thenReturn(type);
        return handler;
    }

    private static OutboxHandler failingHandlerOfType(String type, RuntimeException failure) {
        OutboxHandler handler = handlerOfType(type);
        doThrow(failure).when(handler).handle(any());
        return handler;
    }

    /** UUID → BINARY(16) 大端字节，用于核对完成更新收到的 eventId 参数。 */
    private static byte[] uuidBytes(UUID uuid) {
        return java.nio.ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }
}
