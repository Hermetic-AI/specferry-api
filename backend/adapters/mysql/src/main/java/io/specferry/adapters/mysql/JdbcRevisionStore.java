package io.specferry.adapters.mysql;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.CanonicalJson;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.ChangeCommand;
import io.specferry.core.model.revision.ArchivedWriteException;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.ChangeResult;
import io.specferry.core.model.revision.LineHead;
import io.specferry.core.model.revision.LineNotFoundException;
import io.specferry.core.model.revision.ReplayedChange;
import io.specferry.core.model.revision.RevisionConflict;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.model.revision.StoredObject;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * {@link RevisionStore} 的 JDBC 实现（docs/01 §4「唯一写入口」）。
 *
 * <p>{@link #apply} 在单个数据库事务内按固定顺序完成：锁定 {@code project_line} 水位 → 幂等键回查 →
 * 读取整线 {@code object_head} 当前摘要 → 逐操作校验前置摘要与存在性 → 写 {@code change_set}、
 * {@code object_version}、投影与 outbox → 更新水位。任一步失败整个事务回滚；事务不延伸到 Git 等外部操作。
 *
 * <p>全部时间列使用 UTC（{@link LocalDateTime} 写 DATETIME(6)）；ID 以 BINARY(16) 存小写规范 UUID v4 的大端字节。
 * 本类不做组件扫描注册，由 {@link SpecFerryMysqlAutoConfiguration} 按 Spring Boot 自动配置装配。
 */
public class JdbcRevisionStore implements RevisionStore {

    /** P0 每项目只有 main 协作线（docs/01 §4），协作线首次写入时自动建行。 */
    private static final String DEFAULT_LINE_NAME = "main";

    /** 首次写入并发建线时 InnoDB 可能因间隙锁产生死锁：有限重试独立事务。 */
    private static final int MAX_DEADLOCK_RETRIES = 3;

    /** change_set.source 的 P0 取值：唯一写入口是平台 API。 */
    private static final String CHANGE_SOURCE_API = "api";

    /** outbox 事件类型：变更已应用，交由 Git 同步侧消费（docs/01 §4）。 */
    private static final String OUTBOX_EVENT_TYPE = "change.applied";

    /** outbox 初始状态：等待投递器拉取。 */
    private static final String OUTBOX_STATE_PENDING = "PENDING";

    /** object_version.payload 列的 JSON 解析共用实例；只做树读取，无并发配置需求。 */
    private static final ObjectMapper PAYLOAD_MAPPER = new ObjectMapper();

    /** 扁平形态的外层固定键（docs/01 §2），与 core 的 {@code IrObjectMapper} 口径一致。 */
    private static final Set<String> ENVELOPE_KEYS = Set.of("irVersion", "id", "kind", "parentId", "orderKey");

    private static final String SELECT_LINE_FOR_UPDATE =
            "SELECT head_rev, root_hash, archived_at FROM project_line"
                    + " WHERE project_id = ? AND line_id = ? FOR UPDATE";

    private static final String INSERT_LINE =
            "INSERT INTO project_line(project_id, line_id, name, head_rev, root_hash) VALUES (?, ?, ?, ?, ?)";

    private static final String UPDATE_LINE_HEAD =
            "UPDATE project_line SET head_rev = ?, root_hash = ? WHERE project_id = ? AND line_id = ?";

    private static final String SELECT_IDEM_ROW =
            "SELECT rev, input_hash, root_hash FROM change_set"
                    + " WHERE project_id = ? AND line_id = ? AND actor_id = ? AND idem_key = ?";

    /** 无效果操作也写入幂等回执（V6），同键异体后续仍能判定冲突。 */
    private static final String SELECT_IDEM_RECEIPT =
            "SELECT rev, input_hash, root_hash FROM idempotency_receipt"
                    + " WHERE project_id = ? AND line_id = ? AND actor_id = ? AND idem_key = ?";

    private static final String INSERT_IDEM_RECEIPT =
            "INSERT INTO idempotency_receipt(project_id, line_id, actor_id, idem_key, input_hash, rev, root_hash, created_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String SELECT_LINE_COUNT_FOR_PROJECT =
            "SELECT COUNT(*) FROM project_line WHERE project_id = ?";

    /** 首次写入并发建线前锁项目行，串行化同一项目的建线判定，避免间隙锁死锁。 */
    private static final String SELECT_PROJECT_ARCHIVED =
            "SELECT (state = 'ARCHIVED' OR archived_at IS NOT NULL) FROM project WHERE id = ?";

    private static final String SELECT_CHANGE_SET_ROOT =
            "SELECT root_hash FROM change_set WHERE project_id = ? AND line_id = ? AND rev = ?";

    private static final String SELECT_LINE_HEAD =
            "SELECT head_rev, root_hash FROM project_line WHERE project_id = ? AND line_id = ?";

    /**
     * 导出快照读取：object_head（deleted=false）联 object_version 取 head 指向版本的 payload，
     * 按 order_key（UTF-8 字节序，与写入一致）升序。
     */
    private static final String SELECT_ACTIVE_OBJECTS =
            "SELECT h.object_id, h.parent_id, h.kind, h.order_key, v.payload"
                    + " FROM object_head h JOIN object_version v"
                    + " ON v.project_id = h.project_id AND v.line_id = h.line_id"
                    + " AND v.object_id = h.object_id AND v.rev = h.rev"
                    + " WHERE h.project_id = ? AND h.line_id = ? AND h.deleted = FALSE"
                    + " ORDER BY h.order_key ASC";

    /** 按 ID 集合读取当前活动对象（P2-07：字段权限/增量校验只取涉及对象）。 */
    private static final String SELECT_ACTIVE_OBJECTS_BY_IDS_PREFIX =
            "SELECT h.object_id, h.parent_id, h.kind, h.order_key, v.payload"
                    + " FROM object_head h JOIN object_version v"
                    + " ON v.project_id = h.project_id AND v.line_id = h.line_id"
                    + " AND v.object_id = h.object_id AND v.rev = h.rev"
                    + " WHERE h.project_id = ? AND h.line_id = ? AND h.deleted = FALSE AND h.object_id IN (";

    /** 按类型读取当前活动对象。 */
    private static final String SELECT_ACTIVE_OBJECTS_BY_KIND =
            "SELECT h.object_id, h.parent_id, h.kind, h.order_key, v.payload"
                    + " FROM object_head h JOIN object_version v"
                    + " ON v.project_id = h.project_id AND v.line_id = h.line_id"
                    + " AND v.object_id = h.object_id AND v.rev = h.rev"
                    + " WHERE h.project_id = ? AND h.line_id = ? AND h.deleted = FALSE AND h.kind = ?"
                    + " ORDER BY h.order_key ASC";

    /** 按父 ID 集合读取直接子对象。 */
    private static final String SELECT_ACTIVE_CHILDREN_PREFIX =
            "SELECT h.object_id, h.parent_id, h.kind, h.order_key, v.payload"
                    + " FROM object_head h JOIN object_version v"
                    + " ON v.project_id = h.project_id AND v.line_id = h.line_id"
                    + " AND v.object_id = h.object_id AND v.rev = h.rev"
                    + " WHERE h.project_id = ? AND h.line_id = ? AND h.deleted = FALSE AND h.parent_id IN (";

    /**
     * 固定 revision 读取（docs/01 §4「读取 revision R」、docs/03 §4.1 渲染输入）：每对象取
     * {@code rev ≤ R} 的最新版本；最新版本为墓碑（{@code deleted = TRUE}，payload 为 NULL）或
     * 该版本号之前无版本时，对象不出现。外层五键取自版本 payload（历史准确），不用
     * {@code object_head} 的当前投影——移动/改名后的 head 与历史版本可能不一致。
     */
    private static final String SELECT_OBJECTS_AT_REVISION =
            "SELECT v.payload FROM object_version v"
                    + " WHERE v.project_id = ? AND v.line_id = ? AND v.deleted = FALSE"
                    + " AND v.rev = (SELECT MAX(v2.rev) FROM object_version v2"
                    + " WHERE v2.project_id = v.project_id AND v2.line_id = v.line_id"
                    + " AND v2.object_id = v.object_id AND v2.rev <= ?)";

    /** object_head 不存摘要，当前摘要随版本落在 object_version，按 head 指向的 rev 联接取出。 */
    private static final String SELECT_HEADS =
            "SELECT h.object_id, v.digest, h.deleted"
                    + " FROM object_head h JOIN object_version v"
                    + " ON v.project_id = h.project_id AND v.line_id = h.line_id"
                    + " AND v.object_id = h.object_id AND v.rev = h.rev"
                    + " WHERE h.project_id = ? AND h.line_id = ?";

    private static final String INSERT_CHANGE_SET =
            "INSERT INTO change_set(project_id, line_id, rev, actor_id, source, idem_key, input_hash, root_hash, created_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String INSERT_OBJECT_VERSION =
            "INSERT INTO object_version(project_id, line_id, object_id, rev, deleted, digest, payload)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?)";

    private static final String UPSERT_OBJECT_HEAD =
            "INSERT INTO object_head(project_id, line_id, object_id, rev, parent_id, kind, title,"
                    + " order_key, deleted, method, route)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                    + " ON DUPLICATE KEY UPDATE rev = VALUES(rev), parent_id = VALUES(parent_id),"
                    + " kind = VALUES(kind), title = VALUES(title), order_key = VALUES(order_key),"
                    + " deleted = VALUES(deleted), method = VALUES(method), route = VALUES(route)";

    private static final String INSERT_TOMBSTONE_VERSION =
            "INSERT INTO object_version(project_id, line_id, object_id, rev, deleted, digest, payload)"
                    + " VALUES (?, ?, ?, ?, TRUE, ?, NULL)";

    private static final String TOMBSTONE_OBJECT_HEAD =
            "UPDATE object_head SET rev = ?, deleted = TRUE WHERE project_id = ? AND line_id = ? AND object_id = ?";

    private static final String INSERT_OUTBOX =
            "INSERT INTO outbox(event_id, project_id, line_id, rev, type, state, next_try, lease_until, attempt, payload)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, NULL)";

    private final JdbcTemplate jdbcTemplate;

    private final TransactionTemplate transactions;

    /**
     * 构造存储实例。事务边界由调用方注入的 {@link TransactionTemplate} 决定，通常基于
     * {@link PlatformTransactionManager} 构造（见 {@link SpecFerryMysqlAutoConfiguration}）。
     */
    public JdbcRevisionStore(JdbcTemplate jdbcTemplate, TransactionTemplate transactions) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.transactions = Objects.requireNonNull(transactions, "transactions must not be null");
    }

    @Override
    public Optional<LineHead> head(ObjectId projectId, ObjectId lineId) {
        List<LineHead> rows = jdbcTemplate.query(SELECT_LINE_HEAD, (rs, rowNum) -> new LineHead(
                rs.getLong("head_rev"),
                digestOf(rs, "root_hash")),
                projectId.toBytes(), lineId.toBytes());
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public Optional<LineHead> findLine(ObjectId projectId, ObjectId lineId) {
        return head(projectId, lineId);
    }

    @Override
    public void createLine(ObjectId projectId, ObjectId lineId, String name) {
        Objects.requireNonNull(projectId, "projectId must not be null");
        Objects.requireNonNull(lineId, "lineId must not be null");
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("协作线名称不能为空");
        }
        if (head(projectId, lineId).isPresent()) {
            throw new IllegalArgumentException("协作线已存在: " + lineId.value());
        }
        try {
            jdbcTemplate.update(INSERT_LINE, projectId.toBytes(), lineId.toBytes(), name, 0L,
                    ObjectDigest.emptyRoot().bytes());
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("协作线名称已存在: " + name, e);
        }
    }

    @Override
    public Optional<Sha256Digest> rootAtRevision(ObjectId projectId, ObjectId lineId, long rev) {
        if (rev < 0) {
            return Optional.empty();
        }
        if (rev == 0) {
            return Optional.of(ObjectDigest.emptyRoot());
        }
        List<Sha256Digest> rows = jdbcTemplate.query(SELECT_CHANGE_SET_ROOT,
                (rs, rowNum) -> digestOf(rs, "root_hash"),
                projectId.toBytes(), lineId.toBytes(), rev);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public Optional<ReplayedChange> findByIdemKey(ObjectId projectId, ObjectId lineId, ObjectId actorId, UUID idemKey) {
        List<ReplayedChange> rows = jdbcTemplate.query(SELECT_IDEM_ROW, (rs, rowNum) -> new ReplayedChange(
                rs.getLong("rev"),
                digestOf(rs, "input_hash"),
                digestOf(rs, "root_hash")),
                projectId.toBytes(), lineId.toBytes(), actorId.toBytes(), uuidBytes(idemKey));
        if (rows.isEmpty()) {
            // 无效果操作没有 change_set，回执记录原 rev/root 用于重放与同键异体判定
            rows = jdbcTemplate.query(SELECT_IDEM_RECEIPT, (rs, rowNum) -> new ReplayedChange(
                    rs.getLong("rev"),
                    digestOf(rs, "input_hash"),
                    digestOf(rs, "root_hash")),
                    projectId.toBytes(), lineId.toBytes(), actorId.toBytes(), uuidBytes(idemKey));
        }
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public List<StoredObject> loadAll(ObjectId projectId, ObjectId lineId) {
        List<StoredObject> objects = new ArrayList<>();
        jdbcTemplate.query(SELECT_ACTIVE_OBJECTS, rs -> {
            objects.add(new StoredObject(
                    ObjectId.fromBytes(rs.getBytes("object_id")),
                    ObjectKind.fromCode(rs.getString("kind")),
                    parentIdOf(rs),
                    orderKeyOf(rs),
                    stripEnvelopeKeys(rs.getString("payload"))));
        }, projectId.toBytes(), lineId.toBytes());
        return List.copyOf(objects);
    }

    @Override
    public List<StoredObject> loadByIds(ObjectId projectId, ObjectId lineId, Set<ObjectId> objectIds) {
        if (objectIds == null || objectIds.isEmpty()) {
            return List.of();
        }
        List<ObjectId> ids = objectIds.stream().sorted(Comparator.comparing(ObjectId::value)).toList();
        StringBuilder sql = new StringBuilder(SELECT_ACTIVE_OBJECTS_BY_IDS_PREFIX);
        List<Object> args = new ArrayList<>(2 + ids.size());
        args.add(projectId.toBytes());
        args.add(lineId.toBytes());
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append('?');
            args.add(ids.get(i).toBytes());
        }
        sql.append(") ORDER BY h.order_key ASC");
        List<StoredObject> objects = new ArrayList<>();
        jdbcTemplate.query(sql.toString(), rs -> {
            objects.add(new StoredObject(
                    ObjectId.fromBytes(rs.getBytes("object_id")),
                    ObjectKind.fromCode(rs.getString("kind")),
                    parentIdOf(rs),
                    orderKeyOf(rs),
                    stripEnvelopeKeys(rs.getString("payload"))));
        }, args.toArray());
        return List.copyOf(objects);
    }

    @Override
    public List<StoredObject> loadByKind(ObjectId projectId, ObjectId lineId, ObjectKind kind) {
        List<StoredObject> objects = new ArrayList<>();
        jdbcTemplate.query(SELECT_ACTIVE_OBJECTS_BY_KIND, rs -> {
            objects.add(new StoredObject(
                    ObjectId.fromBytes(rs.getBytes("object_id")),
                    ObjectKind.fromCode(rs.getString("kind")),
                    parentIdOf(rs),
                    orderKeyOf(rs),
                    stripEnvelopeKeys(rs.getString("payload"))));
        }, projectId.toBytes(), lineId.toBytes(), kind.code());
        return List.copyOf(objects);
    }

    @Override
    public List<StoredObject> loadChildren(ObjectId projectId, ObjectId lineId, Set<ObjectId> parentIds) {
        if (parentIds == null || parentIds.isEmpty()) {
            return List.of();
        }
        List<ObjectId> ids = parentIds.stream().sorted(Comparator.comparing(ObjectId::value)).toList();
        StringBuilder sql = new StringBuilder(SELECT_ACTIVE_CHILDREN_PREFIX);
        List<Object> args = new ArrayList<>(2 + ids.size());
        args.add(projectId.toBytes());
        args.add(lineId.toBytes());
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append('?');
            args.add(ids.get(i).toBytes());
        }
        sql.append(") ORDER BY h.order_key ASC");
        List<StoredObject> objects = new ArrayList<>();
        jdbcTemplate.query(sql.toString(), rs -> {
            objects.add(new StoredObject(
                    ObjectId.fromBytes(rs.getBytes("object_id")),
                    ObjectKind.fromCode(rs.getString("kind")),
                    parentIdOf(rs),
                    orderKeyOf(rs),
                    stripEnvelopeKeys(rs.getString("payload"))));
        }, args.toArray());
        return List.copyOf(objects);
    }

    @Override
    public List<StoredObject> loadAtRevision(ObjectId projectId, ObjectId lineId, long rev) {
        List<StoredObject> objects = new ArrayList<>();
        jdbcTemplate.query(SELECT_OBJECTS_AT_REVISION, rs -> {
            objects.add(storedObjectOf(rs.getString("payload")));
        }, projectId.toBytes(), lineId.toBytes(), rev);
        // 与 loadAll 的 ORDER BY h.order_key 同口径：orderKey 升序（同键按 id 字典序稳定排序）
        objects.sort(Comparator.comparing(StoredObject::orderKey).thenComparing(o -> o.id().value()));
        return List.copyOf(objects);
    }

    @Override
    public List<StoredObject> loadPageAtRevision(ObjectId projectId, ObjectId lineId, long rev,
            int offset, long limit) {
        // 墓碑也参与 MAX，避免取到删除前的版本。LIMIT 使派生表先物化，只联接该页正文。
        String sql = """
                SELECT body.payload FROM (
                    SELECT v.project_id, v.line_id, v.object_id, v.rev, v.snapshot_order
                    FROM object_version v FORCE INDEX (ix_snapshot_order)
                    WHERE v.project_id = ? AND v.line_id = ? AND v.deleted = FALSE AND v.rev <= ?
                      AND v.rev = (SELECT MAX(h.rev) FROM object_version h
                          WHERE h.project_id = v.project_id AND h.line_id = v.line_id
                            AND h.object_id = v.object_id AND h.rev <= ?)
                    ORDER BY v.snapshot_order, v.object_id LIMIT ? OFFSET ?
                ) page JOIN object_version body USING (project_id, line_id, object_id, rev)
                ORDER BY page.snapshot_order, page.object_id
                """;
        return jdbcTemplate.query(sql, (rs, row) -> storedObjectOf(rs.getString("payload")),
                projectId.toBytes(), lineId.toBytes(), rev, rev, limit, offset);
    }

    /**
     * 扁平形态 payload → {@link StoredObject}：外层五键（irVersion/id/kind/parentId/orderKey）
     * 承载对象身份与树位置，剥离后得到纯 payload（docs/01 §2）。
     */
    private static StoredObject storedObjectOf(String payloadJson) {
        JsonNode node;
        try {
            node = PAYLOAD_MAPPER.readTree(payloadJson);
        } catch (IOException e) {
            throw new IllegalStateException("object_version.payload 不是合法 JSON", e);
        }
        if (node == null || !node.isObject()) {
            throw new IllegalStateException("object_version.payload 必须是 JSON 对象");
        }
        ObjectNode flat = (ObjectNode) node;
        ObjectId id = ObjectId.of(requireText(flat, "id"));
        ObjectKind kind = ObjectKind.fromCode(requireText(flat, "kind"));
        ObjectId parentId = flat.get("parentId") == null || flat.get("parentId").isNull()
                ? null : ObjectId.of(requireText(flat, "parentId"));
        String orderKey = requireText(flat, "orderKey");
        ENVELOPE_KEYS.forEach(flat::remove);
        return new StoredObject(id, kind, parentId, orderKey, flat);
    }

    /** 外层固定键必须为非空文本，缺失或形状非法即存储损坏，抛出中止读取。 */
    private static String requireText(ObjectNode flat, String field) {
        JsonNode value = flat.get(field);
        if (value == null || !value.isTextual() || value.textValue() == null || value.textValue().isBlank()) {
            throw new IllegalStateException("object_version.payload 缺少合法的外层字段: " + field);
        }
        return value.textValue();
    }

    /** 父目录 ID 列可为 NULL（根目录）。 */
    private static ObjectId parentIdOf(ResultSet rs) throws SQLException {
        byte[] parentId = rs.getBytes("parent_id");
        return parentId == null ? null : ObjectId.fromBytes(parentId);
    }

    /** order_key 以 UTF-8 字节落库，读回按写入字符集还原。 */
    private static String orderKeyOf(ResultSet rs) throws SQLException {
        byte[] orderKey = rs.getBytes("order_key");
        return orderKey == null ? "" : new String(orderKey, StandardCharsets.UTF_8);
    }

    /**
     * payload 列是含外层五键（irVersion/id/kind/parentId/orderKey）的扁平规范化 JSON；
     * 剥离外层键后得到 {@link StoredObject#payload} 语义的纯 payload（docs/01 §2）。
     */
    private static ObjectNode stripEnvelopeKeys(String payloadJson) {
        JsonNode node;
        try {
            node = PAYLOAD_MAPPER.readTree(payloadJson);
        } catch (IOException e) {
            throw new IllegalStateException("object_version.payload 不是合法 JSON", e);
        }
        if (node == null || !node.isObject()) {
            throw new IllegalStateException("object_version.payload 必须是 JSON 对象");
        }
        ObjectNode payload = (ObjectNode) node;
        ENVELOPE_KEYS.forEach(payload::remove);
        return payload;
    }

    @Override
    public ChangeResult apply(ChangeCommand command) {
        for (int attempt = 0; ; attempt++) {
            try {
                boolean nested = TransactionSynchronizationManager.isActualTransactionActive();
                return transactions.execute(status -> doApply(command, nested));
            } catch (CannotAcquireLockException e) {
                // 仅当本次调用拥有独立事务时可安全重试；已在外层事务中时抛出由调用方回滚重试
                if (attempt >= MAX_DEADLOCK_RETRIES - 1 || TransactionSynchronizationManager.isActualTransactionActive()) {
                    throw e;
                }
                try {
                    Thread.sleep(10L * (attempt + 1));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** 事务内的 apply 主体，步骤编号对应类注释与任务说明（docs/01 §4）。 */
    private ChangeResult doApply(ChangeCommand command, boolean nested) {
        byte[] projectId = command.projectId().toBytes();
        byte[] lineId = command.lineId().toBytes();

        // 先项目后协作线，与归档串行。幂等回执在拒绝新写前返回。
        // 已有版本的线只需项目共享锁，不阻塞同项目其他协作线的正常写入。
        String projectLock = command.expectedRev() == 0 ? " FOR UPDATE" : " FOR SHARE";
        boolean projectArchived = jdbcTemplate.queryForList(SELECT_PROJECT_ARCHIVED + projectLock, Boolean.class, projectId)
                .contains(Boolean.TRUE);
        // a. 锁定协作线水位；仅当项目尚无任何协作线时允许自动创建 main 线
        LineRow line = lockOrCreateLine(command.projectId(), command.lineId());
        long headRev = line.headRev();

        // b. 幂等键回查（docs/01 §4：锁定后先查幂等记录——字节相同的重试无视旧水位直接重放）：
        // 同键同体重放原版本，同键异体拒绝
        IdemRow replayed = findIdemRow(projectId, lineId, command.actorId(), command.idemKey());
        if (replayed != null) {
            if (Arrays.equals(replayed.inputHash.bytes(), command.inputHash().bytes())) {
                return new ChangeResult(replayed.rev, replayed.rootHash, true);
            }
            throw new RevisionConflict(RevisionConflict.Reason.IDEM_KEY_CONFLICT, null, headRev);
        }

        if (projectArchived) {
            throw new ArchivedWriteException(ArchivedWriteException.Target.PROJECT);
        }
        if (line.archived()) {
            throw new ArchivedWriteException(ArchivedWriteException.Target.LINE);
        }

        // c. 乐观水位校验
        if (command.expectedRev() != headRev) {
            throw new RevisionConflict(RevisionConflict.Reason.EXPECTED_REV_MISMATCH, null, headRev);
        }

        // 协作线锁串行化写入。外层事务可能在锁前建立快照，确认快照水位仍匹配。
        if (nested && headRev > 0 && head(command.projectId(), command.lineId()).map(LineHead::rev).orElse(-1L) != headRev) {
            throw new RevisionConflict(RevisionConflict.Reason.EXPECTED_REV_MISMATCH, null, headRev);
        }
        // 单对象无效果重试只取目标摘要，实际变更才读取整线。
        ObjectId target = null;
        if (command.ops().size() == 1) {
            ChangeOp op = command.ops().get(0);
            target = op instanceof ChangeOp.Upsert up ? up.object().id() : ((ChangeOp.Delete) op).objectId();
        }
        Map<ObjectId, HeadRow> heads = command.ops().isEmpty() ? Map.of() : loadHeads(projectId, lineId, target);

        // e/f. 逐操作校验前置摘要与存在性，收集实际生效的写入；全部无效果则不增版
        ApplyPlan plan = planOps(command, heads, headRev);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (!plan.hasEffect()) {
            // 无效果操作也写幂等回执（rev=head, root=head），保证同键异体后续 409、同键同体可重放
            jdbcTemplate.update(INSERT_IDEM_RECEIPT, projectId, lineId, command.actorId().toBytes(),
                    uuidBytes(command.idemKey()), command.inputHash().bytes(), headRev, line.rootHash.bytes(), now);
            return new ChangeResult(headRev, line.rootHash, false);
        }

        // g. 计算新根摘要：原活动集 + Upsert − Delete
        long newRev = headRev + 1;
        Map<ObjectId, Sha256Digest> activeSet = new HashMap<>();
        if (target != null) {
            heads = loadHeads(projectId, lineId, null);
        }
        heads.forEach((objectId, row) -> {
            if (!row.deleted) {
                activeSet.put(objectId, row.digest);
            }
        });
        plan.upserts.forEach(object -> activeSet.put(object.id(), ObjectDigest.full(object)));
        plan.deletes.forEach(activeSet::remove);
        Sha256Digest newRoot = ObjectDigest.root(activeSet);

        // h. 提交记录；时间统一 UTC
        jdbcTemplate.update(INSERT_CHANGE_SET, projectId, lineId, newRev, command.actorId().toBytes(),
                CHANGE_SOURCE_API, uuidBytes(command.idemKey()), command.inputHash().bytes(),
                newRoot.bytes(), now);

        // i. 版本与投影写入
        for (int start = 0; start < plan.upserts.size(); start += 256) {
            List<IrObject> chunk = plan.upserts.subList(start, Math.min(start + 256, plan.upserts.size()));
            List<Object[]> versions = new ArrayList<>(chunk.size());
            List<Object[]> projections = new ArrayList<>(chunk.size());
            for (IrObject object : chunk) {
                byte[] id = object.id().toBytes();
                versions.add(new Object[]{projectId, lineId, id, newRev, false,
                        activeSet.get(object.id()).bytes(), flatCanonicalPayload(object)});
                projections.add(new Object[]{projectId, lineId, id, newRev,
                        object.parentId() == null ? null : object.parentId().toBytes(), object.kind().code(),
                        titleOf(object), object.orderKey().getBytes(StandardCharsets.UTF_8), false,
                        methodOf(object), routeOf(object)});
            }
            writeRows(INSERT_OBJECT_VERSION, versions);
            writeRows(UPSERT_OBJECT_HEAD, projections);
        }
        if (!plan.deletes.isEmpty()) {
            writeRows(INSERT_TOMBSTONE_VERSION, plan.deletes.stream().map(id -> new Object[]{
                    projectId, lineId, id.toBytes(), newRev, ObjectDigest.tombstone().bytes()}).toList());
            writeRows(TOMBSTONE_OBJECT_HEAD, plan.deletes.stream().map(id -> new Object[]{
                    newRev, projectId, lineId, id.toBytes()}).toList());
        }

        // j. 同事务写入 outbox 待发布事件，交由投递器按 (state, next_try) 拉取
        jdbcTemplate.update(INSERT_OUTBOX, ObjectId.newId().toBytes(), projectId, lineId, newRev,
                OUTBOX_EVENT_TYPE, OUTBOX_STATE_PENDING, now, 0);

        // k. 推进水位
        jdbcTemplate.update(UPDATE_LINE_HEAD, newRev, newRoot.bytes(), projectId, lineId);

        // l. 返回提交结果
        return new ChangeResult(newRev, newRoot, false);
    }

    /**
     * 锁定协作线水位行；行不存在时仅当项目尚无任何协作线才以空根初始化 main 线，
     * 否则抛 {@link LineNotFoundException}（未知线不再静默建分支）。
     */
    private LineRow lockOrCreateLine(ObjectId projectObjectId, ObjectId lineObjectId) {
        byte[] projectId = projectObjectId.toBytes();
        byte[] lineId = lineObjectId.toBytes();
        List<LineRow> rows = jdbcTemplate.query(SELECT_LINE_FOR_UPDATE, (rs, rowNum) -> new LineRow(
                rs.getLong("head_rev"), digestOf(rs, "root_hash"), rs.getObject("archived_at") != null), projectId, lineId);
        if (!rows.isEmpty()) {
            return rows.get(0);
        }
        Long lineCount = jdbcTemplate.queryForObject(SELECT_LINE_COUNT_FOR_PROJECT, Long.class, projectId);
        if (lineCount != null && lineCount > 0) {
            throw new LineNotFoundException(projectObjectId, lineObjectId);
        }
        Sha256Digest emptyRoot = ObjectDigest.emptyRoot();
        try {
            jdbcTemplate.update(INSERT_LINE, projectId, lineId, DEFAULT_LINE_NAME, 0L, emptyRoot.bytes());
        } catch (DuplicateKeyException e) {
            // 并发首次写入：若另一事务已建同一条线则复用，否则视为未知线
            List<LineRow> reloaded = jdbcTemplate.query(SELECT_LINE_FOR_UPDATE, (rs, rowNum) -> new LineRow(
                    rs.getLong("head_rev"), digestOf(rs, "root_hash"), rs.getObject("archived_at") != null), projectId, lineId);
            if (!reloaded.isEmpty()) {
                return reloaded.get(0);
            }
            throw new LineNotFoundException(projectObjectId, lineObjectId);
        }
        return new LineRow(0L, emptyRoot, false);
    }

    private IdemRow findIdemRow(byte[] projectId, byte[] lineId, ObjectId actorId, UUID idemKey) {
        List<IdemRow> rows = jdbcTemplate.query(SELECT_IDEM_ROW, (rs, rowNum) -> new IdemRow(
                rs.getLong("rev"), digestOf(rs, "input_hash"), digestOf(rs, "root_hash")),
                projectId, lineId, actorId.toBytes(), uuidBytes(idemKey));
        if (rows.isEmpty()) {
            rows = jdbcTemplate.query(SELECT_IDEM_RECEIPT, (rs, rowNum) -> new IdemRow(
                    rs.getLong("rev"), digestOf(rs, "input_hash"), digestOf(rs, "root_hash")),
                    projectId, lineId, actorId.toBytes(), uuidBytes(idemKey));
        }
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<ObjectId, HeadRow> loadHeads(byte[] projectId, byte[] lineId, ObjectId target) {
        Map<ObjectId, HeadRow> heads = new HashMap<>();
        String sql = target == null ? SELECT_HEADS : SELECT_HEADS + " AND h.object_id = ?";
        Object[] args = target == null ? new Object[]{projectId, lineId}
                : new Object[]{projectId, lineId, target.toBytes()};
        jdbcTemplate.query(sql, rs -> {
            HeadRow row = new HeadRow(ObjectId.fromBytes(rs.getBytes("object_id")),
                    digestOf(rs, "digest"), rs.getBoolean("deleted"));
            heads.put(row.objectId, row);
        }, args);
        return heads;
    }

    /** 逐操作校验并收集实际生效的 Upsert / Delete；前置条件不满足即抛 {@link RevisionConflict}。 */
    private ApplyPlan planOps(ChangeCommand command, Map<ObjectId, HeadRow> heads, long headRev) {
        List<IrObject> upserts = new ArrayList<>();
        List<ObjectId> deletes = new ArrayList<>();
        for (ChangeOp op : command.ops()) {
            if (op instanceof ChangeOp.Upsert upsert) {
                IrObject object = upsert.object();
                HeadRow existing = heads.get(object.id());
                if (existing != null && upsert.ifDigest() != null && !upsert.ifDigest().equals(existing.digest)) {
                    throw new RevisionConflict(RevisionConflict.Reason.OBJECT_DIGEST_MISMATCH, object.id(), headRev);
                }
                // docs/01 §4「无语义变化不增版」：内容与当前活动版本一致的重 Upsert 视为无效果
                if (existing != null && !existing.deleted && existing.digest.equals(ObjectDigest.full(object))) {
                    continue;
                }
                upserts.add(object);
            } else if (op instanceof ChangeOp.Delete delete) {
                HeadRow existing = heads.get(delete.objectId());
                if (existing == null) {
                    throw new RevisionConflict(RevisionConflict.Reason.OBJECT_NOT_FOUND, delete.objectId(), headRev);
                }
                if (existing.deleted) {
                    // 幂等删除：已删对象再删无实际效果，不写版本也不增版
                    continue;
                }
                if (delete.ifDigest() != null && !delete.ifDigest().equals(existing.digest)) {
                    throw new RevisionConflict(RevisionConflict.Reason.OBJECT_DIGEST_MISMATCH, delete.objectId(), headRev);
                }
                deletes.add(delete.objectId());
            }
        }
        return new ApplyPlan(upserts, deletes);
    }

    private void writeRows(String sql, List<Object[]> rows) {
        if (rows.size() == 1) {
            jdbcTemplate.update(sql, rows.get(0));
        } else {
            jdbcTemplate.batchUpdate(sql, rows);
        }
    }

    /** 外层固定键与 payload 合成扁平形态后输出规范化 JSON 字符串。 */
    private static String flatCanonicalPayload(IrObject object) {
        ObjectNode flat = object.payload().deepCopy();
        flat.put("irVersion", object.irVersion());
        flat.put("id", object.id().value());
        flat.put("kind", object.kind().code());
        flat.put("parentId", object.parentId() == null ? null : object.parentId().value());
        flat.put("orderKey", object.orderKey());
        return CanonicalJson.canonicalizeToString(flat);
    }

    /** 标题取 manual.summary（存在且为文本时），其余 kind 无标题。 */
    private static String titleOf(IrObject object) {
        JsonNode summary = object.payload().path("manual").path("summary");
        return summary.isTextual() ? summary.textValue() : null;
    }

    /** 路由投影仅对 operation 生效：contract.method / contract.path 保留模板。 */
    private static String methodOf(IrObject object) {
        if (object.kind() != ObjectKind.OPERATION) {
            return null;
        }
        JsonNode method = object.payload().path("contract").path("method");
        return method.isTextual() ? method.textValue() : null;
    }

    /** 路由投影仅对 operation 生效：contract.path。 */
    private static String routeOf(IrObject object) {
        if (object.kind() != ObjectKind.OPERATION) {
            return null;
        }
        JsonNode path = object.payload().path("contract").path("path");
        return path.isTextual() ? path.textValue() : null;
    }

    private static Sha256Digest digestOf(ResultSet rs, String column) throws SQLException {
        return new Sha256Digest(rs.getBytes(column));
    }

    /** UUID 按 BINARY(16) 大端存储，与 ObjectId.toBytes 的字节序一致。 */
    private static byte[] uuidBytes(UUID uuid) {
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }

    /** 协作线水位行。 */
    private record LineRow(long headRev, Sha256Digest rootHash, boolean archived) {
    }

    /** 幂等回查行：历史提交的 rev、请求摘要与当时的根摘要。 */
    private record IdemRow(long rev, Sha256Digest inputHash, Sha256Digest rootHash) {
    }

    /** object_head 当前行：head 指向的版本 rev 与该版本摘要。 */
    private record HeadRow(ObjectId objectId, Sha256Digest digest, boolean deleted) {
    }

    /** 一次提交中实际生效的写入集合。 */
    private record ApplyPlan(List<IrObject> upserts, List<ObjectId> deletes) {

        /** 是否存在实际效果：无操作或全部为幂等删除时不增版。 */
        boolean hasEffect() {
            return !upserts.isEmpty() || !deletes.isEmpty();
        }
    }
}
