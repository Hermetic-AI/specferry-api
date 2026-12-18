package io.specferry.adapters.mysql;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.IrObjectMapper;
import io.specferry.core.model.IrVersion;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.ChangeCommand;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.ChangeResult;
import io.specferry.core.model.sync.SyncBinding;
import io.specferry.core.model.sync.SyncConflictException;
import io.specferry.core.model.sync.SyncPlan;
import io.specferry.core.model.sync.SyncResult;
import io.specferry.core.model.sync.SyncRunState;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link JdbcSyncStore} 单元测试（默认分层 A）：Mockito 打桩 JdbcTemplate 行读取，核对防漂移
 * 令牌公式、幂等 run 重放、待确认 run 互斥与 ack 状态机；不起数据库、不起 Spring。
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class JdbcSyncStoreTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String PATH = "/orders/{id}";

    private static final String SUMMARY = "查询订单";

    private static final String LOCAL_HEAD = "3e4a5f6b7c8d9e0f";

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);

    private final io.specferry.core.model.revision.RevisionStore revisionStore =
            mock(io.specferry.core.model.revision.RevisionStore.class);

    private final JdbcSyncStore store = new JdbcSyncStore(jdbc, directTransactions(), revisionStore);

    // ------------------------------------------------------------------
    // initBinding：幂等与初始化
    // ------------------------------------------------------------------

    @Test
    void initBindingReturnsExistingRowWithoutInsert() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        when(jdbc.query(eq(JdbcSyncStore.SELECT_BINDING_BY_UNIQUE_KEY), any(RowMapper.class),
                any(Object[].class))).thenReturn(List.of(bindingRow(project, line, 3L, 7L)));

        var binding = store.initBinding(project, line, "refs/heads/main", "");

        assertThat(binding.projectId()).isEqualTo(project);
        assertThat(binding.lineId()).isEqualTo(line);
        assertThat(binding.baseRev()).isEqualTo(3L);
        assertThat(binding.generation()).isEqualTo(7L);
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void initBindingInsertsNewRowWithEmptyBaseAndGenerationZero() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        when(jdbc.query(eq(JdbcSyncStore.SELECT_BINDING_BY_UNIQUE_KEY), any(RowMapper.class),
                any(Object[].class))).thenReturn(List.of());

        var binding = store.initBinding(project, line, "refs/heads/main", "docs");

        assertThat(binding.baseRev()).isZero();
        assertThat(binding.baseHead()).isNull();
        assertThat(binding.baseRoot()).isEqualTo(ObjectDigest.emptyRoot());
        assertThat(binding.generation()).isZero();
        assertThat(binding.ref()).isEqualTo("refs/heads/main");
        assertThat(binding.subdir()).isEqualTo("docs");
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(sql.capture(), any(Object[].class));
        assertThat(sql.getValue()).isEqualTo(JdbcSyncStore.INSERT_BINDING);
    }

    // ------------------------------------------------------------------
    // updateBinding：仅更新 ref/subdir，保护基线/代次与唯一键
    // ------------------------------------------------------------------

    @Test
    void updateBindingResetsBaselineOnTargetChange() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        JdbcSyncStore.BindingRow before = bindingRow(project, line, 3L, 5L);
        ObjectId bindingId = ObjectId.fromBytes(before.id());
        JdbcSyncStore.BindingRow after = new JdbcSyncStore.BindingRow(before.id(), project, line,
                "refs/heads/release", "docs", 0L, null, ObjectDigest.emptyRoot(),
                before.generation() + 1, false);
        when(jdbc.query(eq(JdbcSyncStore.SELECT_BINDING_BY_ID_FOR_UPDATE), any(RowMapper.class),
                any(Object[].class))).thenReturn(List.of(before), List.of(after));

        SyncBinding updated = store.updateBinding(bindingId, " refs/heads/release ", "docs");

        assertThat(updated.ref()).isEqualTo("refs/heads/release");
        assertThat(updated.subdir()).isEqualTo("docs");
        assertThat(updated.baseRev()).isZero();
        assertThat(updated.baseHead()).isNull();
        assertThat(updated.generation()).isEqualTo(6L);
        assertThat(updated.disabled()).isFalse();
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(sql.capture(), any(Object[].class));
        assertThat(sql.getValue()).isEqualTo(JdbcSyncStore.UPDATE_BINDING);
        assertThat(JdbcSyncStore.UPDATE_BINDING).contains("ref = ?").contains("subdir = ?")
                .contains("updated_at = ?");
    }

    @Test
    void updateBindingRejectsDisabledBinding() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        JdbcSyncStore.BindingRow disabled = bindingRow(project, line, 3L, 5L, true);
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_BY_ID_FOR_UPDATE, disabled);

        assertThatThrownBy(() -> store.updateBinding(ObjectId.fromBytes(disabled.id()),
                "refs/heads/release", "docs"))
                .isInstanceOfSatisfying(SyncConflictException.class, ex -> {
                    assertThat(ex.reason()).isEqualTo(SyncConflictException.Reason.BASE_EXPIRED);
                    assertThat(ex.getMessage()).contains("禁用");
                });
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void updateBindingRejectsUniqueKeyConflictWithAnotherBinding() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        JdbcSyncStore.BindingRow binding = bindingRow(project, line, 3L, 5L);
        JdbcSyncStore.BindingRow other = new JdbcSyncStore.BindingRow(newIdBytes(), project, line,
                "refs/heads/release", "docs", 0L, null, ObjectDigest.emptyRoot(), 0L, false);
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_BY_ID_FOR_UPDATE, binding);
        when(jdbc.query(eq(JdbcSyncStore.SELECT_BINDING_BY_UNIQUE_KEY), any(RowMapper.class),
                any(Object[].class))).thenReturn(List.of(other));

        assertThatThrownBy(() -> store.updateBinding(ObjectId.fromBytes(binding.id()),
                "refs/heads/release", "docs"))
                .isInstanceOfSatisfying(SyncConflictException.class, ex -> {
                    assertThat(ex.reason()).isEqualTo(SyncConflictException.Reason.BASE_EXPIRED);
                    assertThat(ex.getMessage()).contains("相同");
                });
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void updateBindingRejectsUnknownBinding() {
        when(jdbc.query(eq(JdbcSyncStore.SELECT_BINDING_BY_ID_FOR_UPDATE), any(RowMapper.class),
                any(Object[].class))).thenReturn(List.of());

        assertThatThrownBy(() -> store.updateBinding(ObjectId.newId(), "refs/heads/release", "docs"))
                .isInstanceOf(IllegalStateException.class);
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    // ------------------------------------------------------------------
    // plan：冻结水位、差量与防漂移令牌
    // ------------------------------------------------------------------

    @Test
    void planFreezesRemoteWaterAndDerivesTokenByDocumentedFormula() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        JdbcSyncStore.BindingRow binding = bindingRow(project, line, 2L, 1L);
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_FOR_UPDATE, binding);
        Sha256Digest remoteRoot = Sha256Digest.of("remote-root".getBytes(StandardCharsets.UTF_8));
        when(jdbc.query(eq(JdbcSyncStore.SELECT_LINE_HEAD), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(new JdbcSyncStore.LineRow(5L, remoteRoot)));
        when(jdbc.query(eq(JdbcSyncStore.SELECT_DELTA), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());

        SyncPlan plan = store.plan(project, line);

        assertThat(plan.baseRev()).isEqualTo(2L);
        assertThat(plan.remoteRev()).isEqualTo(5L);
        assertThat(plan.remoteRoot()).isEqualTo(remoteRoot);
        assertThat(plan.generation()).isEqualTo(1L);
        assertThat(plan.changes()).isEmpty();
        // 令牌公式：sha256(绑定id十六进制 | baseRev | baseRootHex | R)
        String material = hex(binding.id()) + "|" + 2L + "|" + binding.baseRoot().toHex() + "|" + 5L + "|1";
        assertThat(plan.planToken()).isEqualTo(
                Sha256Digest.of(material.getBytes(StandardCharsets.UTF_8)).toHex());
    }

    @Test
    void planOnZeroBaseExportsActiveObjectsWithoutDeltaQuery() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_FOR_UPDATE, bindingRow(project, line, 0L, 0L));
        when(jdbc.query(eq(JdbcSyncStore.SELECT_LINE_HEAD), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(new JdbcSyncStore.LineRow(3L, Sha256Digest.of("r".getBytes()))));
        IrObject object = operation("a100");
        ObjectNode flat = flatOf(object);
        when(jdbc.query(eq(JdbcSyncStore.SELECT_FULL_EXPORT), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(new io.specferry.core.model.sync.SyncObjectChange(
                        object.id(), ObjectKind.OPERATION, null, "a100", false,
                        ObjectDigest.full(object), flat)));

        SyncPlan plan = store.plan(project, line);

        assertThat(plan.baseRev()).isZero();
        assertThat(plan.remoteRev()).isEqualTo(3L);
        assertThat(plan.changes()).hasSize(1);
        assertThat(plan.changes().get(0).objectId()).isEqualTo(object.id());
        assertThat(plan.changes().get(0).deleted()).isFalse();
        assertThat(plan.changes().get(0).payload()).isEqualTo(flat);
        verify(jdbc, never()).query(eq(JdbcSyncStore.SELECT_DELTA), any(RowMapper.class), any(Object[].class));
    }

    // ------------------------------------------------------------------
    // applySync：防漂移校验、幂等重放与待确认 run 互斥
    // ------------------------------------------------------------------

    @Test
    void applySyncRejectsStaleGenerationWithoutTouchingRevisionStore() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_FOR_UPDATE, bindingRow(project, line, 3L, 5L));

        assertThatThrownBy(() -> store.applySync(project, line, UUID.randomUUID(), 3L, 3L,
                "aa".repeat(32), 4L, LOCAL_HEAD, List.of(), List.of()))
                .isInstanceOfSatisfying(SyncConflictException.class, ex -> {
                    assertThat(ex.reason()).isEqualTo(SyncConflictException.Reason.BASE_EXPIRED);
                    assertThat(ex.getMessage()).contains("5");
                });
        verify(revisionStore, never()).apply(any());
    }

    @Test
    void applySyncRejectsStaleBaseline() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_FOR_UPDATE, bindingRow(project, line, 3L, 5L));

        assertThatThrownBy(() -> store.applySync(project, line, UUID.randomUUID(), 2L, 3L,
                "aa".repeat(32), 5L, LOCAL_HEAD, List.of(), List.of()))
                .isInstanceOfSatisfying(SyncConflictException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(SyncConflictException.Reason.BASE_EXPIRED));
        verify(revisionStore, never()).apply(any());
    }

    @Test
    void applySyncRejectsPlanTokenOfDriftedBaseline() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        JdbcSyncStore.BindingRow binding = bindingRow(project, line, 3L, 5L);
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_FOR_UPDATE, binding);
        // 绑定当前基线 (3, root) 下 R=4 与计划冻结的 R=3 不符：令牌按当前基线重算即漂移
        assertThatThrownBy(() -> store.applySync(project, line, UUID.randomUUID(), 3L, 3L,
                tokenFor(binding.id(), 3L, binding.baseRoot(), 4L), 5L, LOCAL_HEAD, List.of(), List.of()))
                .isInstanceOfSatisfying(SyncConflictException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(SyncConflictException.Reason.BASE_EXPIRED));
        verify(revisionStore, never()).apply(any());
    }

    @Test
    void applySyncRefusesUnverifiableLegacyRun() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        JdbcSyncStore.BindingRow binding = bindingRow(project, line, 3L, 5L);
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_FOR_UPDATE, binding);
        UUID runId = UUID.randomUUID();
        Sha256Digest resultRoot = Sha256Digest.of("result-root".getBytes(StandardCharsets.UTF_8));
        stubRunLookup(JdbcSyncStore.SELECT_RUN, new JdbcSyncStore.RunRow(
                runId, binding.id(), SyncRunState.DB_APPLIED, 3L, 4L, resultRoot, null, null));
        String token = tokenFor(binding.id(), 3L, binding.baseRoot(), 3L);

        assertThatThrownBy(() -> store.applySync(project, line, runId, 3L, 3L, token, 5L, LOCAL_HEAD,
                List.of(), List.of())).isInstanceOf(SyncConflictException.class).hasMessageContaining("完整输入摘要");
        verify(revisionStore, never()).apply(any());
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void applySyncRejectsWhenAnotherRunIsPendingForSameBinding() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        JdbcSyncStore.BindingRow binding = bindingRow(project, line, 3L, 5L);
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_FOR_UPDATE, binding);
        when(jdbc.query(eq(JdbcSyncStore.SELECT_RUN), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());
        when(jdbc.queryForObject(eq(JdbcSyncStore.SELECT_PENDING_RUN_COUNT), eq(Long.class),
                any(Object[].class))).thenReturn(1L);
        String token = tokenFor(binding.id(), 3L, binding.baseRoot(), 3L);

        assertThatThrownBy(() -> store.applySync(project, line, UUID.randomUUID(), 3L, 3L, token,
                5L, LOCAL_HEAD, List.of(), List.of()))
                .isInstanceOfSatisfying(SyncConflictException.class, ex -> {
                    assertThat(ex.reason()).isEqualTo(SyncConflictException.Reason.BASE_EXPIRED);
                    assertThat(ex.getMessage()).contains("待确认");
                });
        verify(revisionStore, never()).apply(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void applySyncAppliesOpsAndMarksRunDbApplied() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        ObjectId owner = ObjectId.newId();
        JdbcSyncStore.BindingRow binding = bindingRow(project, line, 3L, 5L);
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_FOR_UPDATE, binding);
        when(jdbc.query(eq(JdbcSyncStore.SELECT_RUN), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());
        when(jdbc.queryForObject(eq(JdbcSyncStore.SELECT_PENDING_RUN_COUNT), eq(Long.class),
                any(Object[].class))).thenReturn(0L);
        when(jdbc.query(eq(JdbcSyncStore.SELECT_PROJECT_OWNER), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(owner.toBytes()));
        IrObject object = operation("a100");
        UUID runId = UUID.randomUUID();
        Sha256Digest newRoot = Sha256Digest.of("new-root".getBytes(StandardCharsets.UTF_8));
        when(revisionStore.apply(any(ChangeCommand.class)))
                .thenReturn(new ChangeResult(4L, newRoot, false));
        String token = tokenFor(binding.id(), 3L, binding.baseRoot(), 3L);

        SyncResult result = store.applySync(project, line, runId, 3L, 3L, token, 5L, LOCAL_HEAD,
                List.of(new ChangeOp.Upsert(object, null)), List.of());

        assertThat(result.rev()).isEqualTo(4L);
        assertThat(result.rootHash()).isEqualTo(newRoot);
        assertThat(result.replay()).isFalse();
        // runId 兼作变更幂等键，水位 CAS 用 expectedRev，主体取项目 owner
        ArgumentCaptor<ChangeCommand> command = ArgumentCaptor.forClass(ChangeCommand.class);
        verify(revisionStore).apply(command.capture());
        assertThat(command.getValue().idemKey()).isEqualTo(runId);
        assertThat(command.getValue().expectedRev()).isEqualTo(3L);
        assertThat(command.getValue().actorId()).isEqualTo(owner);
        assertThat(command.getValue().ops()).hasSize(1);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(sql.capture(), any(Object[].class));
        assertThat(sql.getValue()).isEqualTo(JdbcSyncStore.INSERT_RUN_DB_APPLIED);
    }

    @Test
    @SuppressWarnings("unchecked")
    void applySyncContinuesPlannedRunForCrashRecovery() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        ObjectId owner = ObjectId.newId();
        JdbcSyncStore.BindingRow binding = bindingRow(project, line, 3L, 5L);
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_FOR_UPDATE, binding);
        UUID runId = UUID.randomUUID();
        // 崩溃恢复：runId 已有 PLANNED 行，重试继续走（排除自身后无其他待确认 run）
        stubRunLookup(JdbcSyncStore.SELECT_RUN, new JdbcSyncStore.RunRow(
                runId, binding.id(), SyncRunState.PLANNED, 3L, null, null, null, null));
        stubRunLookup(JdbcSyncStore.SELECT_RUN_FOR_UPDATE, new JdbcSyncStore.RunRow(
                runId, binding.id(), SyncRunState.PLANNED, 3L, null, null, null, null));
        when(jdbc.queryForObject(eq(JdbcSyncStore.SELECT_PENDING_RUN_COUNT), eq(Long.class),
                any(Object[].class))).thenReturn(0L);
        when(jdbc.query(eq(JdbcSyncStore.SELECT_PROJECT_OWNER), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(owner.toBytes()));
        when(revisionStore.apply(any(ChangeCommand.class)))
                .thenReturn(new ChangeResult(4L, ObjectDigest.emptyRoot(), false));
        String token = tokenFor(binding.id(), 3L, binding.baseRoot(), 3L);

        SyncResult result = store.applySync(project, line, runId, 3L, 3L, token, 5L, LOCAL_HEAD,
                List.of(), List.of());

        assertThat(result.replay()).isFalse();
        verify(revisionStore).apply(any(ChangeCommand.class));
        verify(jdbc).update(eq(JdbcSyncStore.UPSERT_RUN_DB_APPLIED), any(Object[].class));
    }

    // ------------------------------------------------------------------
    // ack：状态机与幂等
    // ------------------------------------------------------------------

    @Test
    void ackRejectsUnknownRunAsBaseExpired() {
        when(jdbc.query(eq(JdbcSyncStore.SELECT_RUN_FOR_UPDATE), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());

        assertThatThrownBy(() -> store.ack(UUID.randomUUID(), "c0", 4L, ObjectDigest.emptyRoot()))
                .isInstanceOfSatisfying(SyncConflictException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(SyncConflictException.Reason.BASE_EXPIRED));
    }

    @Test
    void ackOnPlannedRunIsIllegalState() {
        UUID runId = UUID.randomUUID();
        byte[] bindingId = newIdBytes();
        stubRunLookup(JdbcSyncStore.SELECT_RUN_FOR_UPDATE, new JdbcSyncStore.RunRow(
                runId, bindingId, SyncRunState.PLANNED, 3L, null, null, null, null));

        assertThatThrownBy(() -> store.ack(runId, "c0", 4L, ObjectDigest.emptyRoot()))
                .isInstanceOf(IllegalStateException.class);
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void ackedRunIsIdempotentAndReturnsCurrentBinding() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        JdbcSyncStore.BindingRow advanced = bindingRow(project, line, 4L, 6L);
        UUID runId = UUID.randomUUID();
        Sha256Digest resultRoot = Sha256Digest.of("result-root".getBytes(StandardCharsets.UTF_8));
        stubRunLookup(JdbcSyncStore.SELECT_RUN_FOR_UPDATE, new JdbcSyncStore.RunRow(
                runId, advanced.id(), SyncRunState.ACKED, 3L, 4L, resultRoot, "c1", null));
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_BY_ID_FOR_UPDATE, advanced);

        var binding = store.ack(runId, "c1", 4L, resultRoot);

        assertThat(binding.baseRev()).isEqualTo(4L);
        assertThat(binding.generation()).isEqualTo(6L);
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void ackOnMismatchedResultIsIllegalState() {
        UUID runId = UUID.randomUUID();
        byte[] bindingId = newIdBytes();
        Sha256Digest resultRoot = Sha256Digest.of("result-root".getBytes(StandardCharsets.UTF_8));
        stubRunLookup(JdbcSyncStore.SELECT_RUN_FOR_UPDATE, new JdbcSyncStore.RunRow(
                runId, bindingId, SyncRunState.DB_APPLIED, 3L, 4L, resultRoot, null, null));
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_BY_ID_FOR_UPDATE,
                bindingRow(ObjectId.newId(), ObjectId.newId(), 3L, 5L));

        // 确认参数与提交结果不一致：客户端自行比对摘要后必然重试，服务端拒绝推进
        assertThatThrownBy(() -> store.ack(runId, "c1", 5L, resultRoot))
                .isInstanceOf(IllegalStateException.class);
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void ackAdvancesBaselineAndGeneration() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        JdbcSyncStore.BindingRow binding = bindingRow(project, line, 3L, 5L);
        UUID runId = UUID.randomUUID();
        Sha256Digest resultRoot = Sha256Digest.of("result-root".getBytes(StandardCharsets.UTF_8));
        stubRunLookup(JdbcSyncStore.SELECT_RUN_FOR_UPDATE, new JdbcSyncStore.RunRow(
                runId, binding.id(), SyncRunState.DB_APPLIED, 3L, 4L, resultRoot, null, null));
        // 两次按 id 重读（推进前校验 + 推进后返回）都得到推进后的行：base=4、generation+1
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_BY_ID_FOR_UPDATE,
                bindingRow(project, line, 4L, 6L));

        var advanced = store.ack(runId, "c1", 4L, resultRoot);

        assertThat(advanced.baseRev()).isEqualTo(4L);
        assertThat(advanced.baseHead()).isEqualTo("head-4");
        assertThat(advanced.generation()).isEqualTo(6L);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc, org.mockito.Mockito.times(2)).update(sql.capture(), any(Object[].class));
        assertThat(sql.getAllValues()).containsExactly(
                JdbcSyncStore.ACK_BINDING, JdbcSyncStore.ACK_RUN);
    }

    // ------------------------------------------------------------------
    // 加固：deleted 列、完整输入校验、操作者归因与绑定/run 生命周期
    // ------------------------------------------------------------------

    @Test
    void fullExportSelectsDeletedColumnForInitialPlan() {
        // N-B01：首次绑定 B=0 全量导出必须选出 deleted 列供 CHANGE_MAPPER 读取
        assertThat(JdbcSyncStore.SELECT_FULL_EXPORT).contains("h.deleted");
    }

    @Test
    void bindingAndRunSqlCarryAttributionColumns() {
        assertThat(JdbcSyncStore.INSERT_BINDING).contains("created_by");
        assertThat(JdbcSyncStore.SELECT_RUN).contains("input_hash").contains("actor_id");
        assertThat(JdbcSyncStore.SELECT_RUN_FOR_UPDATE).contains("input_hash").contains("actor_id");
    }

    @Test
    void applySyncRejectsSameRunIdWithDifferentInput() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        ObjectId actor = ObjectId.newId();
        JdbcSyncStore.BindingRow binding = bindingRow(project, line, 3L, 5L);
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_FOR_UPDATE, binding);
        UUID runId = UUID.randomUUID();
        Sha256Digest storedHash = Sha256Digest.of("other-input".getBytes(StandardCharsets.UTF_8));
        Sha256Digest resultRoot = Sha256Digest.of("result-root".getBytes(StandardCharsets.UTF_8));
        stubRunLookup(JdbcSyncStore.SELECT_RUN, new JdbcSyncStore.RunRow(runId, binding.id(),
                SyncRunState.DB_APPLIED, 3L, 4L, resultRoot, null, null, storedHash, actor));
        String token = tokenFor(binding.id(), 3L, binding.baseRoot(), 3L);

        assertThatThrownBy(() -> store.applySync(project, line, actor, runId, 3L, 3L, token,
                5L, LOCAL_HEAD, List.of(), List.of()))
                .isInstanceOfSatisfying(SyncConflictException.class, ex -> {
                    assertThat(ex.reason()).isEqualTo(SyncConflictException.Reason.BASE_EXPIRED);
                    assertThat(ex.getMessage()).contains("不同");
                });
        verify(revisionStore, never()).apply(any());
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void applySyncReplaysWhenFullInputHashMatches() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        ObjectId actor = ObjectId.newId();
        JdbcSyncStore.BindingRow binding = bindingRow(project, line, 3L, 5L);
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_FOR_UPDATE, binding);
        UUID runId = UUID.randomUUID();
        when(jdbc.query(eq(JdbcSyncStore.SELECT_RUN), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());
        when(jdbc.queryForObject(eq(JdbcSyncStore.SELECT_PENDING_RUN_COUNT), eq(Long.class),
                any(Object[].class))).thenReturn(0L);
        Sha256Digest resultRoot = Sha256Digest.of("result-root".getBytes(StandardCharsets.UTF_8));
        when(revisionStore.apply(any(ChangeCommand.class)))
                .thenReturn(new ChangeResult(4L, resultRoot, false));
        String token = tokenFor(binding.id(), 3L, binding.baseRoot(), 3L);
        List<ChangeOp> ops = List.of(new ChangeOp.Upsert(operation("a100"), null));

        store.applySync(project, line, actor, runId, 3L, 3L, token, 5L, LOCAL_HEAD, ops, List.of());
        ArgumentCaptor<ChangeCommand> command = ArgumentCaptor.forClass(ChangeCommand.class);
        verify(revisionStore).apply(command.capture());
        Sha256Digest storedHash = command.getValue().inputHash();
        assertThat(storedHash).isNotNull();

        // 同 runId 同输入：DB_APPLIED 回放旧结果，不重复写入
        stubRunLookup(JdbcSyncStore.SELECT_RUN, new JdbcSyncStore.RunRow(runId, binding.id(),
                SyncRunState.DB_APPLIED, 3L, 4L, resultRoot, null, null, storedHash, actor));
        SyncResult replay = store.applySync(project, line, actor, runId, 3L, 3L, token, 5L,
                LOCAL_HEAD, ops, List.of());

        assertThat(replay.replay()).isTrue();
        assertThat(replay.rev()).isEqualTo(4L);
        verify(revisionStore, org.mockito.Mockito.times(1)).apply(any(ChangeCommand.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void applySyncUsesRealActorInsteadOfProjectOwner() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        ObjectId actor = ObjectId.newId();
        JdbcSyncStore.BindingRow binding = bindingRow(project, line, 3L, 5L);
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_FOR_UPDATE, binding);
        UUID runId = UUID.randomUUID();
        when(jdbc.query(eq(JdbcSyncStore.SELECT_RUN), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());
        when(jdbc.queryForObject(eq(JdbcSyncStore.SELECT_PENDING_RUN_COUNT), eq(Long.class),
                any(Object[].class))).thenReturn(0L);
        when(revisionStore.apply(any(ChangeCommand.class)))
                .thenReturn(new ChangeResult(4L, ObjectDigest.emptyRoot(), false));
        String token = tokenFor(binding.id(), 3L, binding.baseRoot(), 3L);

        store.applySync(project, line, actor, runId, 3L, 3L, token, 5L, LOCAL_HEAD,
                List.of(), List.of());

        ArgumentCaptor<ChangeCommand> command = ArgumentCaptor.forClass(ChangeCommand.class);
        verify(revisionStore).apply(command.capture());
        assertThat(command.getValue().actorId()).isEqualTo(actor);
        verify(jdbc, never()).query(eq(JdbcSyncStore.SELECT_PROJECT_OWNER), any(RowMapper.class),
                any(Object[].class));
        assertThat(JdbcSyncStore.UPSERT_RUN_DB_APPLIED).contains("input_hash").contains("actor_id");
    }

    @Test
    void planRejectsDisabledBinding() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_FOR_UPDATE, bindingRow(project, line, 2L, 1L, true));

        assertThatThrownBy(() -> store.plan(project, line))
                .isInstanceOfSatisfying(SyncConflictException.class, ex -> {
                    assertThat(ex.reason()).isEqualTo(SyncConflictException.Reason.BASE_EXPIRED);
                    assertThat(ex.getMessage()).contains("禁用");
                });
    }

    @Test
    void applySyncRejectsDisabledBinding() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        JdbcSyncStore.BindingRow binding = bindingRow(project, line, 3L, 5L, true);
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_FOR_UPDATE, binding);
        String token = tokenFor(binding.id(), 3L, binding.baseRoot(), 3L);

        assertThatThrownBy(() -> store.applySync(project, line, ObjectId.newId(), UUID.randomUUID(),
                3L, 3L, token, 5L, LOCAL_HEAD, List.of(), List.of()))
                .isInstanceOfSatisfying(SyncConflictException.class, ex -> {
                    assertThat(ex.reason()).isEqualTo(SyncConflictException.Reason.BASE_EXPIRED);
                    assertThat(ex.getMessage()).contains("禁用");
                });
        verify(revisionStore, never()).apply(any());
    }

    @Test
    void ackRejectsDisabledBinding() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        UUID runId = UUID.randomUUID();
        Sha256Digest resultRoot = Sha256Digest.of("result-root".getBytes(StandardCharsets.UTF_8));
        JdbcSyncStore.BindingRow binding = bindingRow(project, line, 3L, 5L, true);
        stubRunLookup(JdbcSyncStore.SELECT_RUN_FOR_UPDATE, new JdbcSyncStore.RunRow(
                runId, binding.id(), SyncRunState.DB_APPLIED, 3L, 4L, resultRoot, null, null));
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_BY_ID_FOR_UPDATE, binding);

        assertThatThrownBy(() -> store.ack(runId, "c1", 4L, resultRoot))
                .isInstanceOfSatisfying(SyncConflictException.class, ex -> {
                    assertThat(ex.reason()).isEqualTo(SyncConflictException.Reason.BASE_EXPIRED);
                    assertThat(ex.getMessage()).contains("禁用");
                });
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void abandonRunMarksDbAppliedRunAbandonedAndKeepsResult() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        ObjectId actor = ObjectId.newId();
        JdbcSyncStore.BindingRow binding = bindingRow(project, line, 3L, 5L);
        UUID runId = UUID.randomUUID();
        Sha256Digest resultRoot = Sha256Digest.of("result-root".getBytes(StandardCharsets.UTF_8));
        stubRunLookup(JdbcSyncStore.SELECT_RUN_FOR_UPDATE, new JdbcSyncStore.RunRow(
                runId, binding.id(), SyncRunState.DB_APPLIED, 3L, 4L, resultRoot, null, null));
        // 放弃后 findRun 走 SyncRunView 映射：返回 ABANDONED 视图
        when(jdbc.query(eq(JdbcSyncStore.SELECT_RUN), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of(new io.specferry.core.model.sync.SyncRunView(runId,
                        SyncRunState.ABANDONED, 3L, LOCAL_HEAD, 4L, resultRoot, null,
                        "abandoned by " + actor.value(), ObjectId.fromBytes(binding.id()))));

        var view = store.abandonRun(runId, actor);

        assertThat(view.state()).isEqualTo(SyncRunState.ABANDONED);
        assertThat(view.resultRev()).isEqualTo(4L);
        assertThat(view.resultRoot()).isEqualTo(resultRoot);
        verify(jdbc).update(eq(JdbcSyncStore.ABANDON_RUN), any(Object[].class));
    }

    @Test
    void ackRejectsAbandonedRun() {
        UUID runId = UUID.randomUUID();
        stubRunLookup(JdbcSyncStore.SELECT_RUN_FOR_UPDATE, new JdbcSyncStore.RunRow(
                runId, newIdBytes(), SyncRunState.ABANDONED, 3L, 4L, ObjectDigest.emptyRoot(), null, null));

        assertThatThrownBy(() -> store.ack(runId, "c1", 4L, ObjectDigest.emptyRoot()))
                .isInstanceOfSatisfying(SyncConflictException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(SyncConflictException.Reason.BASE_EXPIRED));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void disableBindingMarksDisabledAndIsIdempotent() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        JdbcSyncStore.BindingRow enabled = bindingRow(project, line, 1L, 0L);
        JdbcSyncStore.BindingRow disabled = new JdbcSyncStore.BindingRow(enabled.id(), project, line,
                enabled.ref(), enabled.subdir(), enabled.baseRev(), enabled.baseHead(), enabled.baseRoot(),
                enabled.generation(), true);
        when(jdbc.query(eq(JdbcSyncStore.SELECT_BINDING_BY_ID_FOR_UPDATE), any(RowMapper.class),
                any(Object[].class))).thenReturn(List.of(enabled), List.of(disabled));

        var binding = store.disableBinding(ObjectId.fromBytes(enabled.id()));

        assertThat(binding.disabled()).isTrue();
        assertThat(binding.id()).isEqualTo(ObjectId.fromBytes(enabled.id()));
        verify(jdbc).update(eq(JdbcSyncStore.DISABLE_BINDING), any(Object[].class));
    }

    @Test
    void disableAlreadyDisabledBindingDoesNotUpdate() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        JdbcSyncStore.BindingRow disabled = bindingRow(project, line, 1L, 0L, true);
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_BY_ID_FOR_UPDATE, disabled);

        var binding = store.disableBinding(ObjectId.fromBytes(disabled.id()));

        assertThat(binding.disabled()).isTrue();
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void listBindingsAndFindByIdReturnMappedRows() {
        ObjectId project = ObjectId.newId();
        ObjectId line = ObjectId.newId();
        JdbcSyncStore.BindingRow row = bindingRow(project, line, 1L, 0L, true);
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_LINE_ONLY, row);
        when(jdbc.query(eq(JdbcSyncStore.SELECT_BINDINGS_BY_PROJECT), any(RowMapper.class),
                any(Object[].class))).thenReturn(List.of(row));
        stubBindingLookup(JdbcSyncStore.SELECT_BINDING_BY_ID, row);

        assertThat(store.listBindings(project, line)).hasSize(1);
        assertThat(store.listBindings(project, null)).hasSize(1);
        assertThat(store.findBindingById(ObjectId.fromBytes(row.id())))
                .isPresent()
                .get()
                .satisfies(binding -> {
                    assertThat(binding.id()).isEqualTo(ObjectId.fromBytes(row.id()));
                    assertThat(binding.disabled()).isTrue();
                });
    }

    // ------------------------------------------------------------------
    // 测试辅助
    // ------------------------------------------------------------------

    /** 不经真实事务管理器，直接执行回调：单元测试只关心校验顺序与 SQL。 */
    private static TransactionTemplate directTransactions() {
        return new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                return action.doInTransaction(null);
            }
        };
    }

    private void stubBindingLookup(String sql, JdbcSyncStore.BindingRow row) {
        when(jdbc.query(eq(sql), any(RowMapper.class), any(Object[].class))).thenReturn(List.of(row));
    }

    private void stubRunLookup(String sql, JdbcSyncStore.RunRow row) {
        when(jdbc.query(eq(sql), any(RowMapper.class), any(Object[].class))).thenReturn(List.of(row));
    }

    /** 与 JdbcSyncStore.planToken 相同口径的测试侧重算（互为校验）。 */
    private static String tokenFor(byte[] bindingId, long baseRev, Sha256Digest baseRoot, long remoteRev) {
        String material = hex(bindingId) + "|" + baseRev + "|" + baseRoot.toHex() + "|" + remoteRev + "|5";
        return Sha256Digest.of(material.getBytes(StandardCharsets.UTF_8)).toHex();
    }

    private static String hex(byte[] bytes) {
        return java.util.HexFormat.of().formatHex(bytes);
    }

    private static byte[] newIdBytes() {
        UUID uuid = UUID.randomUUID();
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }

    private static JdbcSyncStore.BindingRow bindingRow(ObjectId project, ObjectId line, long baseRev,
            long generation) {
        return bindingRow(project, line, baseRev, generation, false);
    }

    private static JdbcSyncStore.BindingRow bindingRow(ObjectId project, ObjectId line, long baseRev,
            long generation, boolean disabled) {
        Sha256Digest baseRoot = baseRev == 0
                ? ObjectDigest.emptyRoot()
                : Sha256Digest.of(("base-" + baseRev).getBytes(StandardCharsets.UTF_8));
        String baseHead = baseRev == 0 ? null : "head-" + baseRev;
        return new JdbcSyncStore.BindingRow(newIdBytes(), project, line, "refs/heads/main", "",
                baseRev, baseHead, baseRoot, generation, disabled);
    }

    /** 手工构建扁平 JSON 后经 IrObjectMapper 解析（docs/01 §2）。 */
    private static IrObject operation(String orderKey) {
        ObjectNode flat = MAPPER.createObjectNode();
        flat.put("irVersion", IrVersion.CURRENT);
        flat.put("id", ObjectId.newId().value());
        flat.put("kind", ObjectKind.OPERATION.code());
        flat.putNull("parentId");
        flat.put("orderKey", orderKey);
        flat.put("protocol", "http");
        flat.putObject("contract").put("method", "GET").put("path", PATH);
        flat.putObject("manual").put("summary", SUMMARY);
        return IrObjectMapper.fromFlat(flat);
    }

    private static ObjectNode flatOf(IrObject object) {
        ObjectNode flat = object.payload().deepCopy();
        flat.put("irVersion", object.irVersion());
        flat.put("id", object.id().value());
        flat.put("kind", object.kind().code());
        flat.putNull("parentId");
        flat.put("orderKey", object.orderKey());
        return flat;
    }
}
