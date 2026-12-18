package io.specferry.adapters.mysql;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.CanonicalJson;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.ChangeCommand;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.ChangeResult;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.model.sync.SyncBinding;
import io.specferry.core.model.sync.SyncConflictException;
import io.specferry.core.model.sync.SyncConflictRecord;
import io.specferry.core.model.sync.SyncObjectChange;
import io.specferry.core.model.sync.SyncPlan;
import io.specferry.core.model.sync.SyncResult;
import io.specferry.core.model.sync.SyncRunState;
import io.specferry.core.model.sync.SyncRunView;
import io.specferry.core.model.sync.SyncStore;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link SyncStore} 的 JDBC 实现（docs/01 §5「同步协议与恢复」）。
 *
 * <p>{@link #plan}、{@link #applySync} 与 {@link #ack} 各自在单个数据库事务内完成：plan 锁定绑定行
 * 后冻结远端水位 R 并导出 B→R 差量（不产生版本、不改水位）；applySync 按固定顺序校验绑定状态、
 * 回查幂等 run（同 runId 同输入才重放）、校验防漂移凭据（代次、基线、planToken）、强制「每绑定
 * 至多一个待确认 run」，再以 {@code REQUIRED} 传播调用 {@link JdbcRevisionStore}（与版本写入同
 * 事务），最后落 run 与冲突记录；ack 校验确认参数与提交结果一致后推进基线并递增代次。任一步
 * 失败整个事务回滚；事务不延伸到 Git 等外部操作。
 *
 * <p>planToken 的计算口径：{@code sha256(绑定id十六进制 | baseRev | baseRootHex | R | generation)}，管道分隔。
 * 绑定 id 取 sync_binding 主键 16 字节的小写十六进制。applySync 以绑定当前基线重算比对——绑定一旦
 * ACK 推进基线，旧令牌即刻失效，客户端必须重新 plan（docs/01 §5「防漂移」）。
 *
 * <p>幂等语义：sync_run.input_hash 保存完整规范输入摘要（runId、绑定 id、基线/水位/代次/令牌、
 * localHead、操作者、ops 与 conflicts 全部字段），同 runId 重试必须逐字段一致才重放旧结果；
 * 任一字段（对象内容、冲突处置或操作者）变化一律 409 拒绝。sync_run.actor_id 记录实际操作者，
 * 作为 change_set.actor_id 归因；sync_binding.created_by 记录绑定创建者。
 *
 * <p>plan/applySync 锁定指定绑定，旧请求仅允许唯一启用绑定。ack 从 run 反查绑定。initBinding
 * 按 (project_id, line_id, repo_instance_id, ref, subdir) 唯一键幂等。全部时间列使用 UTC
 * （{@link LocalDateTime} 写 DATETIME(6)）；ID 以 BINARY(16) 存小写规范 UUID v4 的大端字节。
 * 本类不做组件扫描注册，由 {@link SpecFerryMysqlAutoConfiguration} 装配。
 */
public class JdbcSyncStore implements SyncStore {

    /** P0 单实例部署：无设备与实例维度时统一落该占位实例标识。 */
    static final String DEFAULT_REPO_INSTANCE = "default";

    private static final ObjectMapper PAYLOAD_MAPPER = new ObjectMapper();

    private static final HexFormat HEX = HexFormat.of();

    private static final String TOKEN_SEPARATOR = "|";

    /** 兼容旧请求时锁定该线绑定，检查选择是否唯一。 */
    static final String SELECT_BINDING_FOR_UPDATE =
            "SELECT id, project_id, line_id, ref, subdir, base_rev, base_head, base_root, generation, disabled"
                    + " FROM sync_binding WHERE project_id = ? AND line_id = ?"
                    + " ORDER BY created_at ASC FOR UPDATE";

    static final String SELECT_BINDING_LINE_ONLY =
            "SELECT id, project_id, line_id, ref, subdir, base_rev, base_head, base_root, generation, disabled"
                    + " FROM sync_binding WHERE project_id = ? AND line_id = ? ORDER BY created_at ASC";

    static final String SELECT_BINDINGS_BY_PROJECT =
            "SELECT id, project_id, line_id, ref, subdir, base_rev, base_head, base_root, generation, disabled"
                    + " FROM sync_binding WHERE project_id = ? ORDER BY created_at ASC";

    static final String SELECT_BINDING_BY_ID =
            "SELECT id, project_id, line_id, ref, subdir, base_rev, base_head, base_root, generation, disabled"
                    + " FROM sync_binding WHERE id = ?";

    static final String SELECT_BINDING_BY_ID_FOR_UPDATE =
            "SELECT id, project_id, line_id, ref, subdir, base_rev, base_head, base_root, generation, disabled"
                    + " FROM sync_binding WHERE id = ? FOR UPDATE";

    static final String SELECT_BINDING_BY_UNIQUE_KEY =
            "SELECT id, project_id, line_id, ref, subdir, base_rev, base_head, base_root, generation, disabled"
                    + " FROM sync_binding"
                    + " WHERE project_id = ? AND line_id = ? AND repo_instance_id = ? AND ref = ? AND subdir = ?";

    static final String INSERT_BINDING =
            "INSERT INTO sync_binding(id, project_id, line_id, device_id, repo_instance_id, ref, subdir,"
                    + " base_rev, base_head, base_root, generation, disabled, created_by, created_at, updated_at)"
                    + " VALUES (?, ?, ?, NULL, ?, ?, ?, 0, NULL, ?, 0, FALSE, ?, ?, ?)";

    static final String DISABLE_BINDING =
            "UPDATE sync_binding SET disabled = TRUE, updated_at = ? WHERE id = ?";

    /** 目标改变时重新建立基线并废弃旧令牌。 */
    static final String UPDATE_BINDING =
            "UPDATE sync_binding SET ref = ?, subdir = ?, base_rev = 0, base_head = NULL, base_root = ?,"
                    + " generation = generation + 1, updated_at = ? WHERE id = ?";

    static final String ACK_BINDING =
            "UPDATE sync_binding SET base_rev = ?, base_head = ?, base_root = ?, generation = generation + 1,"
                    + " updated_at = ? WHERE id = ?";

    /** 远端水位：协作线行不存在（从未有提交）按空线处理。 */
    static final String SELECT_LINE_HEAD =
            "SELECT head_rev, root_hash FROM project_line WHERE project_id = ? AND line_id = ?";

    /** B=0 全量导出：object_head 活动（deleted=false）对象在 head 指向版本的扁平 payload 与摘要。 */
    static final String SELECT_FULL_EXPORT =
            "SELECT h.object_id, h.parent_id, h.kind, h.order_key, h.deleted, v.digest, v.payload"
                    + " FROM object_head h JOIN object_version v"
                    + " ON v.project_id = h.project_id AND v.line_id = h.line_id"
                    + " AND v.object_id = h.object_id AND v.rev = h.rev"
                    + " WHERE h.project_id = ? AND h.line_id = ? AND h.deleted = FALSE"
                    + " ORDER BY h.object_id ASC";

    /**
     * B&gt;0 增量差量：对象在 (B, R] 内出现过版本，且取该对象 ≤R 的最新版本（可能是墓碑）。
     * 子查询与外层共用上界 R，保证冻结水位内取「每对象末版」。
     */
    static final String SELECT_DELTA =
            "SELECT h.object_id, h.parent_id, h.kind, h.order_key, v.deleted, v.digest, v.payload"
                    + " FROM object_version v JOIN object_head h"
                    + " ON h.project_id = v.project_id AND h.line_id = v.line_id"
                    + " AND h.object_id = v.object_id"
                    + " WHERE v.project_id = ? AND v.line_id = ? AND v.rev > ? AND v.rev <= ?"
                    + " AND v.rev = (SELECT MAX(v2.rev) FROM object_version v2"
                    + " WHERE v2.project_id = v.project_id AND v2.line_id = v.line_id"
                    + " AND v2.object_id = v.object_id AND v2.rev <= ?)"
                    + " ORDER BY v.object_id ASC";

    static final String SELECT_RUN =
            "SELECT run_id, binding_id, expected_rev, result_rev, result_root, result_head,"
                    + " local_head, state, error, input_hash, actor_id FROM sync_run WHERE run_id = ?";

    static final String SELECT_RUN_FOR_UPDATE =
            "SELECT run_id, binding_id, expected_rev, result_rev, result_root, result_head,"
                    + " local_head, state, error, input_hash, actor_id FROM sync_run WHERE run_id = ? FOR UPDATE";

    /** 「每绑定至多一个待确认 run」：排除本次 runId 后统计 PLANNED/DB_APPLIED 行。 */
    static final String SELECT_PENDING_RUN_COUNT =
            "SELECT COUNT(*) FROM sync_run WHERE binding_id = ? AND state IN ('PLANNED', 'DB_APPLIED')"
                    + " AND run_id <> ?";

    /** run 落库：首次插入或崩溃恢复重试（PLANNED 行）统一推进为 DB_APPLIED，并记录输入摘要与操作者。 */
    static final String INSERT_RUN_DB_APPLIED =
            "INSERT INTO sync_run(run_id, binding_id, start_generation, plan_token, base_rev, local_head,"
                    + " expected_rev, result_rev, result_root, result_head, state, error,"
                    + " input_hash, actor_id, created_at, updated_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, 'DB_APPLIED', NULL, ?, ?, ?, ?)";

    static final String UPSERT_RUN_DB_APPLIED = INSERT_RUN_DB_APPLIED
                    + " ON DUPLICATE KEY UPDATE start_generation = VALUES(start_generation),"
                    + " plan_token = VALUES(plan_token), base_rev = VALUES(base_rev),"
                    + " local_head = VALUES(local_head), expected_rev = VALUES(expected_rev),"
                    + " result_rev = VALUES(result_rev), result_root = VALUES(result_root),"
                    + " result_head = NULL, state = 'DB_APPLIED', error = NULL,"
                    + " input_hash = VALUES(input_hash), actor_id = VALUES(actor_id),"
                    + " updated_at = VALUES(updated_at)";

    static final String ACK_RUN =
            "UPDATE sync_run SET state = 'ACKED', result_head = ?, error = NULL, updated_at = ?"
                    + " WHERE run_id = ?";

    /** 放弃待确认 run：保留 result_* 与 actor_id 等审计字段，仅在 error 记录放弃者。 */
    static final String ABANDON_RUN =
            "UPDATE sync_run SET state = 'ABANDONED', error = ?, updated_at = ? WHERE run_id = ?";

    static final String INSERT_CONFLICT =
            "INSERT INTO sync_conflict(run_id, object_id, pointer, base_digest, local_digest, remote_digest,"
                    + " resolution, resolver) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";

    /** 旧签名的提交主体回退：绑定所属项目的 owner（仅兼容未传 actorId 的旧调用）。 */
    static final String SELECT_PROJECT_OWNER =
            "SELECT owner_id FROM project WHERE id = ?";

    private final JdbcTemplate jdbcTemplate;

    private final TransactionTemplate transactions;

    private final RevisionStore revisionStore;

    /**
     * 构造存储实例。事务边界由调用方注入的 {@link TransactionTemplate} 决定，须与
     * {@link JdbcRevisionStore} 出自同一事务管理器，版本写入才能以 REQUIRED 传播并入同事务。
     */
    public JdbcSyncStore(JdbcTemplate jdbcTemplate, TransactionTemplate transactions,
            RevisionStore revisionStore) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.transactions = Objects.requireNonNull(transactions, "transactions must not be null");
        this.revisionStore = Objects.requireNonNull(revisionStore, "revisionStore must not be null");
    }

    @Override
    public SyncBinding initBinding(ObjectId projectId, ObjectId lineId, String ref, String subdir, ObjectId createdBy) {
        String normalizedRef = Objects.requireNonNull(ref, "ref must not be null").trim();
        if (normalizedRef.isEmpty()) {
            throw new IllegalArgumentException("ref 不能为空");
        }
        String normalizedSubdir = subdir == null ? "" : subdir;
        List<BindingRow> existing = jdbcTemplate.query(SELECT_BINDING_BY_UNIQUE_KEY,
                BINDING_MAPPER, projectId.toBytes(), lineId.toBytes(), DEFAULT_REPO_INSTANCE,
                normalizedRef, normalizedSubdir);
        if (!existing.isEmpty()) {
            return existing.get(0).toBinding();
        }
        byte[] id = newIdBytes();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbcTemplate.update(INSERT_BINDING, id, projectId.toBytes(), lineId.toBytes(),
                DEFAULT_REPO_INSTANCE, normalizedRef, normalizedSubdir,
                ObjectDigest.emptyRoot().bytes(), createdBy == null ? null : createdBy.toBytes(), now, now);
        return new SyncBinding(ObjectId.fromBytes(id), projectId, lineId, normalizedRef, normalizedSubdir,
                0L, null, ObjectDigest.emptyRoot(), 0L, false);
    }

    @Override
    public Optional<SyncBinding> findBinding(ObjectId projectId, ObjectId lineId) {
        List<BindingRow> rows = jdbcTemplate.query(SELECT_BINDING_LINE_ONLY, BINDING_MAPPER,
                projectId.toBytes(), lineId.toBytes());
        List<BindingRow> enabled = rows.stream().filter(row -> !row.disabled()).toList();
        return enabled.size() == 1 ? Optional.of(enabled.get(0).toBinding()) : Optional.empty();
    }

    @Override
    public Optional<SyncBinding> findBindingById(ObjectId bindingId) {
        List<BindingRow> rows = jdbcTemplate.query(SELECT_BINDING_BY_ID, BINDING_MAPPER, bindingId.toBytes());
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0).toBinding());
    }

    @Override
    public List<SyncBinding> listBindings(ObjectId projectId, ObjectId lineId) {
        List<BindingRow> rows = lineId == null
                ? jdbcTemplate.query(SELECT_BINDINGS_BY_PROJECT, BINDING_MAPPER, projectId.toBytes())
                : jdbcTemplate.query(SELECT_BINDING_LINE_ONLY, BINDING_MAPPER,
                        projectId.toBytes(), lineId.toBytes());
        return rows.stream().map(BindingRow::toBinding).toList();
    }

    @Override
    public SyncBinding disableBinding(ObjectId bindingId) {
        Objects.requireNonNull(bindingId, "bindingId must not be null");
        return transactions.execute(status -> doDisableBinding(bindingId));
    }

    private SyncBinding doDisableBinding(ObjectId bindingId) {
        BindingRow binding = lockBindingById(bindingId.toBytes());
        if (binding.disabled()) {
            return binding.toBinding();
        }
        jdbcTemplate.update(DISABLE_BINDING, LocalDateTime.now(ZoneOffset.UTC), bindingId.toBytes());
        return lockBindingById(bindingId.toBytes()).toBinding();
    }

    @Override
    public SyncBinding updateBinding(ObjectId bindingId, String ref, String subdir) {
        Objects.requireNonNull(bindingId, "bindingId must not be null");
        String normalizedRef = Objects.requireNonNull(ref, "ref must not be null").trim();
        if (normalizedRef.isEmpty()) {
            throw new IllegalArgumentException("ref 不能为空");
        }
        String normalizedSubdir = subdir == null ? "" : subdir;
        return transactions.execute(status -> doUpdateBinding(bindingId, normalizedRef, normalizedSubdir));
    }

    /** 更新主体：锁定绑定行 → 校验存在/未禁用 → 唯一键冲突预检 → 重置基线。 */
    private SyncBinding doUpdateBinding(ObjectId bindingId, String ref, String subdir) {
        BindingRow binding = lockBindingById(bindingId.toBytes());
        requireEnabled(binding, "更新绑定");
        if (binding.ref().equals(ref) && binding.subdir().equals(subdir)) {
            return binding.toBinding();
        }
        Long pending = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_run WHERE binding_id = ? AND state IN ('PLANNED','DB_APPLIED')",
                Long.class, binding.id());
        if (pending != null && pending > 0) {
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                    "请先确认或放弃待处理的同步，再修改目标");
        }
        // 唯一键 uq_binding(project_id, line_id, repo_instance_id, ref, subdir) 预检：冲突 409
        List<BindingRow> occupied = jdbcTemplate.query(SELECT_BINDING_BY_UNIQUE_KEY, BINDING_MAPPER,
                binding.projectId().toBytes(), binding.lineId().toBytes(), DEFAULT_REPO_INSTANCE, ref, subdir);
        for (BindingRow row : occupied) {
            if (!Arrays.equals(row.id(), binding.id())) {
                throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                        "同一协作线已存在相同 ref/subdir 的同步绑定，请更换 ref 或 subdir");
            }
        }
        try {
            jdbcTemplate.update(UPDATE_BINDING, ref, subdir, ObjectDigest.emptyRoot().bytes(), LocalDateTime.now(ZoneOffset.UTC),
                    bindingId.toBytes());
        } catch (DuplicateKeyException e) {
            // 并发下唯一键兜底
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                    "同一协作线已存在相同 ref/subdir 的同步绑定，请更换 ref 或 subdir");
        }
        return lockBindingById(bindingId.toBytes()).toBinding();
    }

    @Override
    public SyncPlan plan(ObjectId projectId, ObjectId lineId, ObjectId bindingId) {
        return transactions.execute(status -> doPlan(projectId, lineId, bindingId));
    }

    /** plan 主体：锁定绑定行 → 冻结水位 → 导出差量 → 计算防漂移令牌；全程只读。 */
    private SyncPlan doPlan(ObjectId projectId, ObjectId lineId, ObjectId bindingId) {
        BindingRow binding = lockBinding(projectId, lineId, bindingId);
        requireEnabled(binding, "生成同步计划");
        LineRow line = readLine(projectId, lineId);
        // 基线超出当前水位（如服务从旧备份恢复）：无法给出可信差量，按基线过期处理
        if (line.headRev < binding.baseRev()) {
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                    "绑定基线 " + binding.baseRev() + " 超出当前水位 " + line.headRev()
                            + "，请重新绑定建立基线");
        }
        List<SyncObjectChange> changes = binding.baseRev == 0
                ? fullExport(projectId, lineId)
                : delta(projectId, lineId, binding.baseRev, line.headRev);
        String token = planToken(binding.id, binding.baseRev, binding.baseRoot, line.headRev, binding.generation());
        return new SyncPlan(token, binding.baseRev, binding.baseRoot, line.headRev, line.rootHash,
                changes, binding.generation, ObjectId.fromBytes(binding.id()));
    }

    @Override
    public SyncResult applySync(ObjectId projectId, ObjectId lineId, ObjectId actorId, UUID runId, long baseRev,
            long expectedRev, String planToken, long generation, String localHead,
            List<ChangeOp> ops, List<SyncConflictRecord> conflicts, ObjectId bindingId, Runnable validateNewRun) {
        return transactions.execute(status -> doApplySync(projectId, lineId, actorId, runId, baseRev, expectedRev,
                planToken, generation, localHead, ops, conflicts, bindingId, validateNewRun));
    }

    /** applySync 主体，步骤编号对应接口契约（docs/01 §5「提交」）。 */
    private SyncResult doApplySync(ObjectId projectId, ObjectId lineId, ObjectId actorId, UUID runId, long baseRev,
            long expectedRev, String planToken, long generation, String localHead,
            List<ChangeOp> ops, List<SyncConflictRecord> conflicts, ObjectId bindingId, Runnable validateNewRun) {
        // 1. 锁定绑定行并检查是否已禁用
        BindingRow binding = lockBinding(projectId, lineId, bindingId);
        requireEnabled(binding, "应用同步");
        // 2. 幂等回查：已提交（DB_APPLIED/ACKED）的同 runId 必须完整输入一致才重放旧结果
        RunRow run = findRunRow(runId);
        if (run != null && run.state() == SyncRunState.PLANNED) {
            run = lockRunRow(runId);
        }
        if (run != null && !Arrays.equals(run.bindingId(), binding.id())) {
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                    "该 runId 已用于其他绑定，请更换 runId 并重新 plan");
        }
        if (run != null && (run.state() == SyncRunState.DB_APPLIED || run.state() == SyncRunState.ACKED)) {
            if (run.inputHash() == null) {
                throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                        "历史运行缺少完整输入摘要，请先查询运行结果，无法验证重试请求");
            }
            ObjectId replayActor = resolveActor(projectId, actorId);
            Sha256Digest requestHash = inputHash(binding.id(), runId, baseRev, expectedRev, generation,
                    planToken, localHead, replayActor, ops, conflicts);
            if (!run.inputHash().equals(requestHash)) {
                throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                        "同一 runId 已用于不同的同步输入（对象、冲突处置或操作者发生变化），请更换 runId 并重新 plan");
            }
            return new SyncResult(run.resultRev(), run.resultRoot(), true, ObjectId.fromBytes(binding.id()));
        }
        if (run != null && (run.state() == SyncRunState.ABANDONED || run.state() == SyncRunState.FAILED)) {
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                    "该同步 run 已" + (run.state() == SyncRunState.ABANDONED ? "放弃" : "失败")
                            + "，请使用新的 runId 并重新 plan");
        }
        // 3. 防漂移校验：代次、基线与令牌必须与绑定当前状态一致
        if (generation != binding.generation()) {
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                    "绑定代次已推进，当前为 " + binding.generation() + "，请重新 plan");
        }
        if (baseRev != binding.baseRev()) {
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                    "绑定基线已推进，当前为 " + binding.baseRev() + "，请重新 plan");
        }
        if (!planToken(binding.id(), baseRev, binding.baseRoot(), expectedRev, binding.generation()).equals(planToken)) {
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                    "planToken 与绑定当前基线不符，计划已过期，请重新 plan");
        }
        // 4. 每绑定只允许一个待确认 run（排除本次 runId 自身的崩溃恢复重试）
        if (run == null || run.state() == SyncRunState.PLANNED) {
            Long pending = jdbcTemplate.queryForObject(SELECT_PENDING_RUN_COUNT, Long.class,
                    binding.id(), uuidBytes(runId));
            if (pending != null && pending > 0) {
                throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                        "该绑定已有待确认的同步 run，请先完成或放弃后再发起新的同步");
            }
        }
        // 5. 完整输入摘要与提交主体：真实操作者作为 change_set.actor_id，并写入 run 审计列
        ObjectId effectiveActor = resolveActor(projectId, actorId);
        Sha256Digest requestHash = inputHash(binding.id(), runId, baseRev, expectedRev, generation,
                planToken, localHead, effectiveActor, ops, conflicts);
        if (run != null && run.state() == SyncRunState.PLANNED && run.inputHash() != null
                && !run.inputHash().equals(requestHash)) {
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                    "同一 runId 的同步输入与已受理记录不一致，请更换 runId 并重新 plan");
        }
        validateNewRun.run();
        // 6. 版本写入：同事务（REQUIRED 传播），runId 兼作变更幂等键
        ChangeResult result = revisionStore.apply(new ChangeCommand(projectId, lineId, effectiveActor, runId,
                expectedRev, requestHash, ops));
        // 7. 落 run（首次插入或 PLANNED 恢复统一推进为 DB_APPLIED）与冲突记录
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        // 新 run 只允许 INSERT，避免并发的其他绑定以同一 runId 覆写成功结果。
        try {
            jdbcTemplate.update(run == null ? INSERT_RUN_DB_APPLIED : UPSERT_RUN_DB_APPLIED,
                uuidBytes(runId), binding.id(), generation,
                Sha256Digest.ofHex(planToken).bytes(), baseRev, localHead == null ? "" : localHead,
                expectedRev, result.rev(), result.rootHash().bytes(), requestHash.bytes(),
                effectiveActor.toBytes(), now, now);
        } catch (DuplicateKeyException duplicate) {
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED, "该 runId 已被使用");
        }
        insertConflicts(runId, conflicts);
        // 8. 返回提交结果（结果摘要由服务端独立计算，客户端自行比对）
        return new SyncResult(result.rev(), result.rootHash(), result.replay(), ObjectId.fromBytes(binding.id()));
    }

    @Override
    public Optional<SyncRunView> findRun(UUID runId) {
        List<SyncRunView> rows = jdbcTemplate.query(SELECT_RUN, RUN_VIEW_MAPPER, uuidBytes(runId));
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public SyncRunView abandonRun(UUID runId, ObjectId actorId) {
        Objects.requireNonNull(runId, "runId must not be null");
        Objects.requireNonNull(actorId, "actorId must not be null");
        return transactions.execute(status -> doAbandonRun(runId, actorId));
    }

    /** abandon 主体：仅 PLANNED/DB_APPLIED 可放弃；保留 result 与 actor 等审计字段。 */
    private SyncRunView doAbandonRun(UUID runId, ObjectId actorId) {
        RunRow run = lockRunRow(runId);
        if (run == null) {
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                    "同步 run 不存在，请重新 plan 建立基线");
        }
        if (run.state() == SyncRunState.ABANDONED) {
            return findRun(runId).orElseThrow(() -> new IllegalStateException("同步 run 不存在"));
        }
        if (run.state() != SyncRunState.PLANNED && run.state() != SyncRunState.DB_APPLIED) {
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                    "仅待确认的同步 run 可以放弃（当前 state=" + run.state().name() + "）");
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbcTemplate.update(ABANDON_RUN, "abandoned by " + actorId.value(), now, uuidBytes(runId));
        return findRun(runId).orElseThrow(() -> new IllegalStateException("同步 run 放弃后查询失败"));
    }

    @Override
    public SyncBinding ack(UUID runId, String resultHead, long rev, Sha256Digest rootHash,
            ObjectId projectId, ObjectId lineId, ObjectId bindingId) {
        return transactions.execute(status -> doAck(runId, resultHead, rev, rootHash, projectId, lineId, bindingId));
    }

    /** ack 主体：校验 run 状态与确认参数后推进基线并递增代次；ACKED 重入幂等返回当前绑定。 */
    private SyncBinding doAck(UUID runId, String resultHead, long rev, Sha256Digest rootHash,
            ObjectId projectId, ObjectId lineId, ObjectId bindingId) {
        RunRow run = lockRunRow(runId);
        if (run == null) {
            // docs/01 §5：run 查不到（含服务从旧备份恢复）按基线过期处理，客户端重新 plan
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                    "同步 run 不存在，请重新 plan 建立基线");
        }
        if (run.state() == SyncRunState.ABANDONED) {
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                    "同步 run 已放弃，不能确认，请重新 plan");
        }
        if (run.state() != SyncRunState.DB_APPLIED && run.state() != SyncRunState.ACKED) {
            throw new IllegalStateException("同步 run 尚未提交，不能确认（state=" + run.state().name() + "）");
        }
        BindingRow binding = lockBindingById(run.bindingId());
        if (projectId != null) {
            checkContext(binding, projectId, lineId, bindingId);
        }
        requireEnabled(binding, "确认同步 run");
        if (run.resultRev() == null || run.resultRoot() == null || rev != run.resultRev()
                || !rootHash.equals(run.resultRoot())) {
            throw new IllegalStateException("确认参数与提交结果不一致：期望 rev="
                    + run.resultRev() + "、root=" + (run.resultRoot() == null ? null : run.resultRoot().toHex()));
        }
        if (run.state() == SyncRunState.ACKED) {
            if (!Objects.equals(run.resultHead(), resultHead)) {
                throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED, "确认提交与历史记录不一致");
            }
            return binding.toBinding();
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbcTemplate.update(ACK_BINDING, rev, resultHead, rootHash.bytes(), now, binding.id());
        jdbcTemplate.update(ACK_RUN, resultHead, now, uuidBytes(runId));
        return lockBindingById(binding.id()).toBinding();
    }

    // ------------------------------------------------------------------
    // 行读取与映射
    // ------------------------------------------------------------------

    private BindingRow lockBinding(ObjectId projectId, ObjectId lineId, ObjectId bindingId) {
        if (bindingId != null) {
            BindingRow binding = lockBindingById(bindingId.toBytes());
            checkContext(binding, projectId, lineId, bindingId);
            return binding;
        }
        List<BindingRow> rows = jdbcTemplate.query(SELECT_BINDING_FOR_UPDATE, BINDING_MAPPER,
                projectId.toBytes(), lineId.toBytes());
        if (rows.isEmpty()) {
            throw new IllegalStateException("同步绑定不存在");
        }
        List<BindingRow> enabled = rows.stream().filter(row -> !row.disabled()).toList();
        if (enabled.size() != 1) {
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                    enabled.isEmpty() ? "绑定已禁用" : "存在多个启用绑定，请指定 bindingId");
        }
        return enabled.get(0);
    }

    private static void checkContext(BindingRow binding, ObjectId projectId, ObjectId lineId, ObjectId bindingId) {
        if (!binding.projectId().equals(projectId) || !binding.lineId().equals(lineId)
                || (bindingId != null && !Arrays.equals(binding.id(), bindingId.toBytes()))) {
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED, "同步绑定与请求上下文不匹配");
        }
    }

    private BindingRow lockBindingById(byte[] bindingId) {
        List<BindingRow> rows = jdbcTemplate.query(SELECT_BINDING_BY_ID_FOR_UPDATE, BINDING_MAPPER, bindingId);
        if (rows.isEmpty()) {
            throw new IllegalStateException("同步绑定不存在（binding_id="
                    + HEX.formatHex(bindingId) + "）");
        }
        return rows.get(0);
    }

    /** 冻结远端水位：协作线行不存在（从未有提交）按 rev=0 与空线根摘要处理。 */
    private LineRow readLine(ObjectId projectId, ObjectId lineId) {
        List<LineRow> rows = jdbcTemplate.query(SELECT_LINE_HEAD, LINE_MAPPER,
                projectId.toBytes(), lineId.toBytes());
        return rows.isEmpty() ? new LineRow(0L, ObjectDigest.emptyRoot()) : rows.get(0);
    }

    private List<SyncObjectChange> fullExport(ObjectId projectId, ObjectId lineId) {
        return jdbcTemplate.query(SELECT_FULL_EXPORT, CHANGE_MAPPER, projectId.toBytes(), lineId.toBytes());
    }

    private List<SyncObjectChange> delta(ObjectId projectId, ObjectId lineId, long baseRev, long remoteRev) {
        return jdbcTemplate.query(SELECT_DELTA, CHANGE_MAPPER,
                projectId.toBytes(), lineId.toBytes(), baseRev, remoteRev, remoteRev);
    }

    private RunRow findRunRow(UUID runId) {
        List<RunRow> rows = jdbcTemplate.query(SELECT_RUN, RUN_ROW_MAPPER, uuidBytes(runId));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private RunRow lockRunRow(UUID runId) {
        List<RunRow> rows = jdbcTemplate.query(SELECT_RUN_FOR_UPDATE, RUN_ROW_MAPPER, uuidBytes(runId));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 已禁用绑定拒绝 plan/apply/ack（409 BASE_EXPIRED 语义）。 */
    private static void requireEnabled(BindingRow binding, String action) {
        if (binding.disabled()) {
            throw new SyncConflictException(SyncConflictException.Reason.BASE_EXPIRED,
                    "同步绑定已禁用，无法" + action + "，请重新绑定后再试");
        }
    }

    /** 提交主体：新路径直接使用传入的真实操作者；仅旧签名（actorId=null）回退项目 owner。 */
    private ObjectId resolveActor(ObjectId projectId, ObjectId actorId) {
        return actorId != null ? actorId : ownerOf(projectId);
    }

    /** 旧签名回退：同步变更的提交主体取项目 owner；项目行缺失属装配/数据错误（端点已先过 RBAC）。 */
    private ObjectId ownerOf(ObjectId projectId) {
        List<byte[]> owners = jdbcTemplate.query(SELECT_PROJECT_OWNER,
                (rs, rowNum) -> rs.getBytes("owner_id"), projectId.toBytes());
        if (owners.isEmpty() || owners.get(0) == null) {
            throw new IllegalStateException("项目不存在，无法确定同步提交主体：projectId=" + projectId.value());
        }
        return ObjectId.fromBytes(owners.get(0));
    }

    private void insertConflicts(UUID runId, List<SyncConflictRecord> conflicts) {
        if (conflicts == null) {
            return;
        }
        for (SyncConflictRecord conflict : conflicts) {
            jdbcTemplate.update(INSERT_CONFLICT, uuidBytes(runId), conflict.objectId().toBytes(),
                    conflict.pointer(),
                    digestBytes(conflict.baseDigest()), digestBytes(conflict.localDigest()),
                    digestBytes(conflict.remoteDigest()), conflict.resolution(), conflict.resolver());
        }
    }

    private static byte[] digestBytes(Sha256Digest digest) {
        return digest == null ? null : digest.bytes();
    }

    // ------------------------------------------------------------------
    // 防漂移令牌与请求语义摘要
    // ------------------------------------------------------------------

    /**
     * planToken = sha256(绑定id十六进制 | baseRev | baseRootHex | R | generation)。applySync 以绑定当前基线重算，
     * 与客户端回传值比对；绑定 ACK 推进基线后旧令牌必然失配（docs/01 §5「防漂移」）。
     */
    private static String planToken(byte[] bindingId, long baseRev, Sha256Digest baseRoot, long remoteRev, long generation) {
        String material = HEX.formatHex(bindingId) + TOKEN_SEPARATOR + baseRev
                + TOKEN_SEPARATOR + baseRoot.toHex() + TOKEN_SEPARATOR + remoteRev + TOKEN_SEPARATOR + generation;
        return Sha256Digest.of(material.getBytes(StandardCharsets.UTF_8)).toHex();
    }

    /**
     * 同步应用的完整规范输入摘要：覆盖 runId、绑定 id、防漂移凭据（baseRev/expectedRev/generation/
     * planToken）、localHead、操作者 actorId、全部操作（含 ifDigest 与扁平对象）以及全部冲突处置
     * （对象、指针、摘要三元组、处置结论与处置人），经 {@link CanonicalJson} 规范化后取 SHA-256。
     * 同一 runId 只有该摘要完全一致才允许重放旧结果。
     */
    private static Sha256Digest inputHash(byte[] bindingId, UUID runId, long baseRev, long expectedRev,
            long generation, String planToken, String localHead, ObjectId actorId,
            List<ChangeOp> ops, List<SyncConflictRecord> conflicts) {
        ObjectNode semantic = PAYLOAD_MAPPER.createObjectNode();
        semantic.put("runId", runId.toString());
        semantic.put("bindingId", HEX.formatHex(bindingId));
        semantic.put("baseRev", baseRev);
        semantic.put("expectedRev", expectedRev);
        semantic.put("generation", generation);
        semantic.put("planToken", planToken);
        semantic.put("localHead", localHead == null ? "" : localHead);
        semantic.put("actorId", actorId.value());
        ArrayNode changes = semantic.putArray("changes");
        for (ChangeOp op : ops) {
            ObjectNode node = changes.addObject();
            if (op instanceof ChangeOp.Upsert upsert) {
                node.put("op", "upsert");
                node.set("object", flatNode(upsert.object()));
                putIfDigest(node, upsert.ifDigest());
            } else if (op instanceof ChangeOp.Delete delete) {
                node.put("op", "delete");
                node.put("id", delete.objectId().value());
                putIfDigest(node, delete.ifDigest());
            }
        }
        ArrayNode conflictNodes = semantic.putArray("conflicts");
        if (conflicts != null) {
            for (SyncConflictRecord conflict : conflicts) {
                ObjectNode node = conflictNodes.addObject();
                node.put("objectId", conflict.objectId().value());
                node.put("pointer", conflict.pointer());
                putDigestField(node, "baseDigest", conflict.baseDigest());
                putDigestField(node, "localDigest", conflict.localDigest());
                putDigestField(node, "remoteDigest", conflict.remoteDigest());
                node.put("resolution", conflict.resolution());
                node.put("resolver", conflict.resolver());
            }
        }
        return Sha256Digest.of(CanonicalJson.canonicalize(semantic));
    }

    private static void putIfDigest(ObjectNode node, Sha256Digest ifDigest) {
        if (ifDigest != null) {
            node.put("ifDigest", ifDigest.toHex());
        }
    }

    private static void putDigestField(ObjectNode node, String field, Sha256Digest digest) {
        node.put(field, digest == null ? null : digest.toHex());
    }

    /** 外层固定键与 payload 合成扁平形态（docs/01 §2），与版本落库口径一致。 */
    private static ObjectNode flatNode(IrObject object) {
        ObjectNode flat = object.payload().deepCopy();
        flat.put("irVersion", object.irVersion());
        flat.put("id", object.id().value());
        flat.put("kind", object.kind().code());
        flat.put("parentId", object.parentId() == null ? null : object.parentId().value());
        flat.put("orderKey", object.orderKey());
        return flat;
    }

    private static byte[] newIdBytes() {
        return uuidBytes(UUID.randomUUID());
    }

    /** UUID 按 BINARY(16) 大端存储，与 ObjectId.toBytes 的字节序一致。 */
    private static byte[] uuidBytes(UUID uuid) {
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }

    /** {@link #uuidBytes} 的逆变换：16 字节大端还原 UUID（不用 nameUUIDFromBytes，其会改写版本位）。 */
    private static UUID uuidFromBytes(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        return new UUID(buffer.getLong(), buffer.getLong());
    }

    private static Sha256Digest digestOf(ResultSet rs, String column) throws SQLException {
        byte[] bytes = rs.getBytes(column);
        return bytes == null ? null : new Sha256Digest(bytes);
    }

    private static ObjectId objectIdOf(ResultSet rs, String column) throws SQLException {
        byte[] bytes = rs.getBytes(column);
        return bytes == null ? null : ObjectId.fromBytes(bytes);
    }

    /** object_version.payload 为扁平形态 JSON（外层五键与 payload 同层）；墓碑行为 NULL。 */
    private static ObjectNode payloadOf(ResultSet rs) throws SQLException {
        String payloadJson = rs.getString("payload");
        if (payloadJson == null) {
            return null;
        }
        JsonNode node;
        try {
            node = PAYLOAD_MAPPER.readTree(payloadJson);
        } catch (IOException e) {
            throw new IllegalStateException("object_version.payload 不是合法 JSON", e);
        }
        return node.isObject() ? (ObjectNode) node : null;
    }

    // ------------------------------------------------------------------
    // 行视图与 RowMapper
    // ------------------------------------------------------------------

    /** sync_binding 行；id 供 planToken 计算与绑定标识使用，disabled 控制生命周期。 */
    record BindingRow(byte[] id, ObjectId projectId, ObjectId lineId, String ref, String subdir,
            long baseRev, String baseHead, Sha256Digest baseRoot, long generation, boolean disabled) {

        /** 兼容旧 9 参构造：默认未禁用。 */
        BindingRow(byte[] id, ObjectId projectId, ObjectId lineId, String ref, String subdir,
                long baseRev, String baseHead, Sha256Digest baseRoot, long generation) {
            this(id, projectId, lineId, ref, subdir, baseRev, baseHead, baseRoot, generation, false);
        }

        SyncBinding toBinding() {
            return new SyncBinding(ObjectId.fromBytes(id), projectId, lineId, ref, subdir,
                    baseRev, baseHead, baseRoot, generation, disabled);
        }
    }

    /** project_line 水位行的只读视图。 */
    record LineRow(long headRev, Sha256Digest rootHash) {
    }

    /** sync_run 行；resultRev/resultRoot 在 PLANNED 态为 null；inputHash/actorId 为 V6 加固列。 */
    record RunRow(UUID runId, byte[] bindingId, SyncRunState state, long expectedRev,
            Long resultRev, Sha256Digest resultRoot, String resultHead, String error,
            Sha256Digest inputHash, ObjectId actorId) {

        /** 兼容旧 8 参构造：无输入摘要与操作者。 */
        RunRow(UUID runId, byte[] bindingId, SyncRunState state, long expectedRev,
                Long resultRev, Sha256Digest resultRoot, String resultHead, String error) {
            this(runId, bindingId, state, expectedRev, resultRev, resultRoot, resultHead, error, null, null);
        }
    }

    private static final org.springframework.jdbc.core.RowMapper<BindingRow> BINDING_MAPPER =
            (rs, rowNum) -> new BindingRow(rs.getBytes("id"), ObjectId.fromBytes(rs.getBytes("project_id")),
                    ObjectId.fromBytes(rs.getBytes("line_id")), rs.getString("ref"), rs.getString("subdir"),
                    rs.getLong("base_rev"), rs.getString("base_head"), digestOf(rs, "base_root"),
                    rs.getLong("generation"), rs.getBoolean("disabled"));

    private static final org.springframework.jdbc.core.RowMapper<LineRow> LINE_MAPPER =
            (rs, rowNum) -> new LineRow(rs.getLong("head_rev"), digestOf(rs, "root_hash"));

    private static final org.springframework.jdbc.core.RowMapper<SyncObjectChange> CHANGE_MAPPER =
            (rs, rowNum) -> {
                ObjectId parentId = rs.getBytes("parent_id") == null
                        ? null : ObjectId.fromBytes(rs.getBytes("parent_id"));
                boolean deleted = rs.getBoolean("deleted");
                return new SyncObjectChange(ObjectId.fromBytes(rs.getBytes("object_id")),
                        ObjectKind.fromCode(rs.getString("kind")), parentId, rs.getString("order_key"),
                        deleted, digestOf(rs, "digest"), deleted ? null : payloadOf(rs));
            };

    private static final org.springframework.jdbc.core.RowMapper<RunRow> RUN_ROW_MAPPER =
            (rs, rowNum) -> new RunRow(uuidFromBytes(rs.getBytes("run_id")),
                    rs.getBytes("binding_id"), SyncRunState.valueOf(rs.getString("state")),
                    rs.getLong("expected_rev"),
                    rs.getObject("result_rev") == null ? null : rs.getLong("result_rev"),
                    digestOf(rs, "result_root"), rs.getString("result_head"), rs.getString("error"),
                    digestOf(rs, "input_hash"), objectIdOf(rs, "actor_id"));

    private static final org.springframework.jdbc.core.RowMapper<SyncRunView> RUN_VIEW_MAPPER =
            (rs, rowNum) -> new SyncRunView(uuidFromBytes(rs.getBytes("run_id")),
                    SyncRunState.valueOf(rs.getString("state")), rs.getLong("expected_rev"),
                    rs.getString("local_head"),
                    rs.getObject("result_rev") == null ? null : rs.getLong("result_rev"),
                    digestOf(rs, "result_root"), rs.getString("result_head"), rs.getString("error"),
                    ObjectId.fromBytes(rs.getBytes("binding_id")));
}
