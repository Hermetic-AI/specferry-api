package io.specferry.adapters.mysql;

import com.fasterxml.jackson.databind.JsonNode;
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
import io.specferry.core.model.revision.LineNotFoundException;
import io.specferry.core.model.revision.RevisionConflict;
import io.specferry.core.model.revision.StoredObject;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link JdbcRevisionStore} 的真实 MySQL 集成测试（docs/01 §4、§5）。纯 JUnit 直连，不起 Spring 容器。
 *
 * <p>需要环境变量 {@code SF_IT_MYSQL_URL} / {@code SF_IT_MYSQL_USER} / {@code SF_IT_MYSQL_PASSWORD}；
 * 未设置 {@code SF_IT_MYSQL_URL} 时整类跳过，默认构建（无外部依赖）保持全绿。
 */
@EnabledIfEnvironmentVariable(named = JdbcRevisionStoreIT.ENV_URL, matches = ".+")
class JdbcRevisionStoreIT {

    static final String ENV_URL = "SF_IT_MYSQL_URL";
    private static final String ENV_USER = "SF_IT_MYSQL_USER";
    private static final String ENV_PASSWORD = "SF_IT_MYSQL_PASSWORD";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String ORDER_PATH = "/orders/{id}";
    private static final String ORDER_SUMMARY = "查询订单";
    private static final String ORDER_KEY = "a100";

    private JdbcTemplate jdbc;
    private JdbcRevisionStore store;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                requireEnv(ENV_URL), requireEnv(ENV_USER), requireEnv(ENV_PASSWORD));
        Flyway.configure().dataSource(dataSource).load().migrate();
        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        store = new JdbcRevisionStore(new JdbcTemplate(dataSource),
                new TransactionTemplate(transactionManager));
        jdbc = new JdbcTemplate(dataSource);
    }

    @Test
    void firstWriteOnEmptyLineCreatesLineAndAssignsRevOne() {
        ObjectId projectId = ObjectId.newId();
        ObjectId lineId = ObjectId.newId();
        IrObject object = operation(ORDER_KEY, ORDER_PATH, ORDER_SUMMARY);

        assertThat(store.head(projectId, lineId)).isEmpty();

        ChangeResult result = store.apply(command(projectId, lineId, 0L, upsert(object)));

        assertThat(result.replay()).isFalse();
        assertThat(result.rev()).isEqualTo(1L);

        // head 变为 (1, 非空 root)
        var head = store.head(projectId, lineId).orElseThrow();
        assertThat(head.rev()).isEqualTo(1L);
        assertThat(head.rootHash()).isNotEqualTo(ObjectDigest.emptyRoot());
        // root 与重查 object_head 活动 digest 后重算的根摘要一致
        assertThat(head.rootHash()).isEqualTo(ObjectDigest.root(activeDigests(projectId, lineId)));

        // 投影字段：标题、路由、排序键与活动状态
        ObjectHeadView view = headView(projectId, lineId, object.id());
        assertThat(view.deleted()).isFalse();
        assertThat(view.kind()).isEqualTo(ObjectKind.OPERATION.code());
        assertThat(view.title()).isEqualTo(ORDER_SUMMARY);
        assertThat(view.method()).isEqualTo("GET");
        assertThat(view.route()).isEqualTo(ORDER_PATH);
        assertThat(view.orderKey()).isEqualTo(ORDER_KEY.getBytes(StandardCharsets.UTF_8));

        // 版本 payload 为扁平形态的规范化 JSON（外层固定键与 payload 同层）
        JsonNode payload = versionPayloadOrThrow(projectId, lineId, object.id(), 1L);
        assertThat(payload.get("irVersion").asInt()).isEqualTo(IrVersion.CURRENT);
        assertThat(payload.get("id").asText()).isEqualTo(object.id().value());
        assertThat(payload.get("kind").asText()).isEqualTo(ObjectKind.OPERATION.code());
        assertThat(payload.get("orderKey").asText()).isEqualTo(ORDER_KEY);
        assertThat(payload.get("protocol").asText()).isEqualTo("http");
        assertThat(payload.get("contract").get("path").asText()).isEqualTo(ORDER_PATH);

        // 同事务写入 outbox 待发布事件
        OutboxView outbox = outboxView(projectId, lineId);
        assertThat(outbox.rev()).isEqualTo(1L);
        assertThat(outbox.type()).isEqualTo("change.applied");
        assertThat(outbox.state()).isEqualTo("PENDING");
        assertThat(outbox.attempt()).isZero();
    }

    @Test
    void expectedRevMismatchReportsCurrentRev() {
        ObjectId projectId = ObjectId.newId();
        ObjectId lineId = ObjectId.newId();
        assertThat(store.apply(command(projectId, lineId, 0L, upsert(operation(ORDER_KEY, ORDER_PATH, ORDER_SUMMARY))))
                .rev()).isEqualTo(1L);

        assertThatThrownBy(() -> store.apply(command(projectId, lineId, 0L, upsert(operation(ORDER_KEY, ORDER_PATH, ORDER_SUMMARY)))))
                .isInstanceOfSatisfying(RevisionConflict.class, conflict -> {
                    assertThat(conflict.reason()).isEqualTo(RevisionConflict.Reason.EXPECTED_REV_MISMATCH);
                    assertThat(conflict.currentRev()).isEqualTo(1L);
                });
    }

    @Test
    void sameIdemKeySameBodyReplaysAndDifferentBodyConflicts() {
        ObjectId projectId = ObjectId.newId();
        ObjectId lineId = ObjectId.newId();
        // 幂等键按 (项目, 线, 主体, 幂等键) 归属，重试必须复用同一主体
        ObjectId actorId = ObjectId.newId();
        UUID idemKey = UUID.randomUUID();
        IrObject object = operation(ORDER_KEY, ORDER_PATH, ORDER_SUMMARY);
        Sha256Digest inputHash = Sha256Digest.of("same-body".getBytes(StandardCharsets.UTF_8));

        ChangeResult first = store.apply(new ChangeCommand(projectId, lineId, actorId, idemKey,
                0L, inputHash, List.of(new ChangeOp.Upsert(object, null))));
        assertThat(first.rev()).isEqualTo(1L);
        assertThat(first.replay()).isFalse();

        // 同键同体：重放原 revision（expectedRev 先于幂等回查校验，取当前水位），根摘要取 change_set 当时的行
        ChangeResult replay = store.apply(new ChangeCommand(projectId, lineId, actorId, idemKey,
                first.rev(), inputHash, List.of(new ChangeOp.Upsert(object, null))));
        assertThat(replay.replay()).isTrue();
        assertThat(replay.rev()).isEqualTo(1L);
        assertThat(replay.rootHash()).isEqualTo(first.rootHash());
        assertThat(store.head(projectId, lineId).orElseThrow().rev()).isEqualTo(1L);

        // 同键异体：409 语义的幂等键冲突
        Sha256Digest otherInputHash = Sha256Digest.of("different-body".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> store.apply(new ChangeCommand(projectId, lineId, actorId, idemKey,
                first.rev(), otherInputHash, List.of(new ChangeOp.Upsert(operation(ORDER_KEY, "/other", ORDER_SUMMARY), null)))))
                .isInstanceOfSatisfying(RevisionConflict.class, conflict -> {
                    assertThat(conflict.reason()).isEqualTo(RevisionConflict.Reason.IDEM_KEY_CONFLICT);
                    assertThat(conflict.currentRev()).isEqualTo(1L);
                });
    }

    @Test
    void upsertWithStaleIfDigestConflictsAndFreshIfDigestApplies() {
        ObjectId projectId = ObjectId.newId();
        ObjectId lineId = ObjectId.newId();
        IrObject object = operation(ORDER_KEY, ORDER_PATH, ORDER_SUMMARY);
        assertThat(store.apply(command(projectId, lineId, 0L, upsert(object))).rev()).isEqualTo(1L);

        // 客户端持有过期摘要 → 摘要前置条件不满足
        Sha256Digest staleDigest = Sha256Digest.of("stale-copy".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> store.apply(command(projectId, lineId, 1L,
                upsert(withSameIdAndChangedPath(object, "/orders/{oid}"), staleDigest))))
                .isInstanceOfSatisfying(RevisionConflict.class, conflict -> {
                    assertThat(conflict.reason()).isEqualTo(RevisionConflict.Reason.OBJECT_DIGEST_MISMATCH);
                    assertThat(conflict.objectId()).isEqualTo(object.id());
                    assertThat(conflict.currentRev()).isEqualTo(1L);
                });

        // 客户端基于当前版本提出修改并携带正确前置摘要 → 成功推进
        ChangeResult result = store.apply(command(projectId, lineId, 1L,
                upsert(withSameIdAndChangedPath(object, "/orders/{oid}"), ObjectDigest.full(object))));
        assertThat(result.rev()).isEqualTo(2L);
        assertThat(result.replay()).isFalse();

        var head = store.head(projectId, lineId).orElseThrow();
        assertThat(head.rev()).isEqualTo(2L);
        assertThat(head.rootHash()).isEqualTo(ObjectDigest.root(activeDigests(projectId, lineId)));
        assertThat(headView(projectId, lineId, object.id()).route()).isEqualTo("/orders/{oid}");
    }

    @Test
    void deleteMissingObjectConflicts() {
        ObjectId projectId = ObjectId.newId();
        ObjectId lineId = ObjectId.newId();
        ObjectId missingId = ObjectId.newId();

        assertThatThrownBy(() -> store.apply(command(projectId, lineId, 0L, delete(missingId))))
                .isInstanceOfSatisfying(RevisionConflict.class, conflict -> {
                    assertThat(conflict.reason()).isEqualTo(RevisionConflict.Reason.OBJECT_NOT_FOUND);
                    assertThat(conflict.objectId()).isEqualTo(missingId);
                    assertThat(conflict.currentRev()).isZero();
                });
    }

    @Test
    void deleteExistingObjectWritesTombstoneAndLeavesActiveSet() {
        ObjectId projectId = ObjectId.newId();
        ObjectId lineId = ObjectId.newId();
        IrObject object = operation(ORDER_KEY, ORDER_PATH, ORDER_SUMMARY);
        assertThat(store.apply(command(projectId, lineId, 0L, upsert(object))).rev()).isEqualTo(1L);

        ChangeResult result = store.apply(command(projectId, lineId, 1L, delete(object.id())));
        assertThat(result.rev()).isEqualTo(2L);
        assertThat(result.replay()).isFalse();

        // object_head 标记墓碑，对象从活动集合消失
        assertThat(headView(projectId, lineId, object.id()).deleted()).isTrue();
        assertThat(activeDigests(projectId, lineId)).isEmpty();
        assertThat(store.head(projectId, lineId).orElseThrow().rootHash())
                .isEqualTo(ObjectDigest.root(Map.of()));
    }

    @Test
    void redeleteDeletedObjectHasNoEffectAndDoesNotBumpRev() {
        ObjectId projectId = ObjectId.newId();
        ObjectId lineId = ObjectId.newId();
        IrObject object = operation(ORDER_KEY, ORDER_PATH, ORDER_SUMMARY);
        assertThat(store.apply(command(projectId, lineId, 0L, upsert(object))).rev()).isEqualTo(1L);
        assertThat(store.apply(command(projectId, lineId, 1L, delete(object.id()))).rev()).isEqualTo(2L);

        // 幂等删除：无实际效果，不写版本也不增版
        ChangeResult result = store.apply(command(projectId, lineId, 2L, delete(object.id())));
        assertThat(result.rev()).isEqualTo(2L);
        assertThat(result.replay()).isFalse();

        var head = store.head(projectId, lineId).orElseThrow();
        assertThat(head.rev()).isEqualTo(2L);
        assertThat(head.rootHash()).isEqualTo(ObjectDigest.root(Map.of()));
        assertThat(changeSetCount(projectId, lineId)).isEqualTo(2L);
    }

    @Test
    void loadAllReturnsActiveObjectsInOrderKeyOrderWithoutEnvelopeKeys() {
        ObjectId projectId = ObjectId.newId();
        ObjectId lineId = ObjectId.newId();
        IrObject first = operation("0002", "/orders/{id}", ORDER_SUMMARY);
        IrObject second = schema("0001", "OrderView");

        store.apply(command(projectId, lineId, 0L, upsert(first)));
        store.apply(command(projectId, lineId, 1L, upsert(second)));

        List<StoredObject> objects = store.loadAll(projectId, lineId);
        // orderKey 升序：schema(0001) 在 operation(0002) 之前
        assertThat(objects).hasSize(2);
        assertThat(objects.get(0).orderKey()).isEqualTo("0001");
        assertThat(objects.get(1).orderKey()).isEqualTo("0002");

        StoredObject schemaObject = objects.get(0);
        assertThat(schemaObject.id()).isEqualTo(second.id());
        assertThat(schemaObject.kind()).isEqualTo(ObjectKind.SCHEMA);
        assertThat(schemaObject.parentId()).isNull();
        // payload 为纯 payload：外层五键已剥离（docs/01 §2 扁平形态的读侧契约）
        assertThat(schemaObject.payload().has("irVersion")).isFalse();
        assertThat(schemaObject.payload().has("id")).isFalse();
        assertThat(schemaObject.payload().has("kind")).isFalse();
        assertThat(schemaObject.payload().has("parentId")).isFalse();
        assertThat(schemaObject.payload().has("orderKey")).isFalse();
        assertThat(schemaObject.payload().path("name").asText()).isEqualTo("OrderView");

        StoredObject operationObject = objects.get(1);
        assertThat(operationObject.kind()).isEqualTo(ObjectKind.OPERATION);
        assertThat(operationObject.payload().path("contract").path("path").asText()).isEqualTo(ORDER_PATH);
    }

    @Test
    void loadAllExcludesDeletedObjects() {
        ObjectId projectId = ObjectId.newId();
        ObjectId lineId = ObjectId.newId();
        IrObject kept = operation("0001", "/orders/{id}", ORDER_SUMMARY);
        IrObject removed = operation("0002", "/orders", ORDER_SUMMARY);
        store.apply(command(projectId, lineId, 0L, upsert(kept)));
        store.apply(command(projectId, lineId, 1L, upsert(removed)));

        assertThat(store.loadAll(projectId, lineId)).hasSize(2);

        store.apply(command(projectId, lineId, 2L, delete(removed.id())));

        List<StoredObject> objects = store.loadAll(projectId, lineId);
        assertThat(objects).hasSize(1);
        assertThat(objects.get(0).id()).isEqualTo(kept.id());
    }

    @Test
    void unknownLineOnProjectWithExistingLineThrowsLineNotFound() {
        ObjectId projectId = ObjectId.newId();
        ObjectId mainLineId = ObjectId.newId();
        ObjectId otherLineId = ObjectId.newId();
        assertThat(store.apply(command(projectId, mainLineId, 0L,
                upsert(operation(ORDER_KEY, ORDER_PATH, ORDER_SUMMARY)))).rev()).isEqualTo(1L);

        // 项目已有协作线：未知 lineId 不再静默创建第二条 main 线
        assertThatThrownBy(() -> store.apply(command(projectId, otherLineId, 0L,
                upsert(operation(ORDER_KEY, ORDER_PATH, ORDER_SUMMARY)))))
                .isInstanceOfSatisfying(LineNotFoundException.class, ex -> {
                    assertThat(ex.projectId()).isEqualTo(projectId);
                    assertThat(ex.lineId()).isEqualTo(otherLineId);
                });
        assertThat(store.head(projectId, otherLineId)).isEmpty();
    }

    @Test
    void explicitCreateLineSupportsMultipleLinesAndRejectsDuplicateName() {
        ObjectId projectId = ObjectId.newId();
        ObjectId mainLineId = ObjectId.newId();
        ObjectId devLineId = ObjectId.newId();
        store.createLine(projectId, mainLineId, "main");
        store.createLine(projectId, devLineId, "dev");

        assertThat(store.head(projectId, mainLineId).orElseThrow().rev()).isZero();
        assertThat(store.head(projectId, devLineId).orElseThrow().rootHash()).isEqualTo(ObjectDigest.emptyRoot());
        assertThatThrownBy(() -> store.createLine(projectId, ObjectId.newId(), "dev"))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(store.apply(command(projectId, mainLineId, 0L,
                upsert(operation(ORDER_KEY, ORDER_PATH, ORDER_SUMMARY)))).rev()).isEqualTo(1L);
        assertThat(store.apply(command(projectId, devLineId, 0L,
                upsert(operation(ORDER_KEY, "/dev/orders", ORDER_SUMMARY)))).rev()).isEqualTo(1L);
        assertThat(store.loadAll(projectId, mainLineId)).hasSize(1);
        assertThat(store.loadAll(projectId, devLineId)).hasSize(1);
    }

    @Test
    void noEffectApplyWritesReceiptAndRootAtRevisionReadsChangeSet() {
        ObjectId projectId = ObjectId.newId();
        ObjectId lineId = ObjectId.newId();
        ObjectId actorId = ObjectId.newId();
        UUID firstKey = UUID.randomUUID();
        UUID noopKey = UUID.randomUUID();
        IrObject object = operation(ORDER_KEY, ORDER_PATH, ORDER_SUMMARY);
        Sha256Digest inputHash = Sha256Digest.of("noop-body".getBytes(StandardCharsets.UTF_8));

        ChangeResult first = store.apply(new ChangeCommand(projectId, lineId, actorId, firstKey, 0L,
                inputHash, List.of(new ChangeOp.Upsert(object, null))));
        assertThat(first.rev()).isEqualTo(1L);

        // 无效果操作（新键重 Upsert 相同内容）也写幂等回执：rev=head, root=head
        ChangeResult noop = store.apply(new ChangeCommand(projectId, lineId, actorId, noopKey, 1L,
                inputHash, List.of(new ChangeOp.Upsert(object, null))));
        assertThat(noop.rev()).isEqualTo(1L);
        assertThat(noop.replay()).isFalse();
        assertThat(noop.rootHash()).isEqualTo(first.rootHash());
        var replayed = store.findByIdemKey(projectId, lineId, actorId, noopKey).orElseThrow();
        assertThat(replayed.rev()).isEqualTo(1L);
        assertThat(replayed.inputHash()).isEqualTo(inputHash);
        assertThat(replayed.rootHash()).isEqualTo(first.rootHash());

        // 同键同体：从幂等回执重放原 rev/root
        ChangeResult replay = store.apply(new ChangeCommand(projectId, lineId, actorId, noopKey, 1L,
                inputHash, List.of(new ChangeOp.Upsert(object, null))));
        assertThat(replay.rev()).isEqualTo(1L);
        assertThat(replay.replay()).isTrue();
        assertThat(replay.rootHash()).isEqualTo(first.rootHash());

        // 同键异体：即使无版本写入，也按回执判定 409
        assertThatThrownBy(() -> store.apply(new ChangeCommand(projectId, lineId, actorId, noopKey, 1L,
                Sha256Digest.of("other-body".getBytes(StandardCharsets.UTF_8)),
                List.of(new ChangeOp.Upsert(operation(ORDER_KEY, "/other", ORDER_SUMMARY), null)))))
                .isInstanceOfSatisfying(RevisionConflict.class,
                        conflict -> assertThat(conflict.reason()).isEqualTo(RevisionConflict.Reason.IDEM_KEY_CONFLICT));

        assertThat(store.rootAtRevision(projectId, lineId, 0L)).contains(ObjectDigest.emptyRoot());
        assertThat(store.rootAtRevision(projectId, lineId, 1L)).contains(first.rootHash());
        assertThat(store.rootAtRevision(projectId, lineId, 2L)).isEmpty();
        assertThat(store.rootAtRevision(projectId, lineId, -1L)).isEmpty();
    }

    // ------------------------------------------------------------------
    // 测试辅助
    // ------------------------------------------------------------------

    /** 构造一次变更命令；inputHash 取任意固定语义摘要即可触发幂等分支。 */
    private static ChangeCommand command(ObjectId projectId, ObjectId lineId, long expectedRev, ChangeOp op) {
        return new ChangeCommand(projectId, lineId, ObjectId.newId(), UUID.randomUUID(), expectedRev,
                Sha256Digest.of((projectId.value() + "@" + expectedRev).getBytes(StandardCharsets.UTF_8)),
                List.of(op));
    }

    private static ChangeOp.Upsert upsert(IrObject object) {
        return new ChangeOp.Upsert(object, null);
    }

    private static ChangeOp.Upsert upsert(IrObject object, Sha256Digest ifDigest) {
        return new ChangeOp.Upsert(object, ifDigest);
    }

    private static ChangeOp.Delete delete(ObjectId objectId) {
        return new ChangeOp.Delete(objectId, null);
    }

    /** 手工构建扁平 JSON 后经 IrObjectMapper 解析（docs/01 §2：外层固定键与其余 payload 平铺同层）。 */
    private static IrObject operation(String orderKey, String path, String summary) {
        ObjectNode flat = MAPPER.createObjectNode();
        flat.put("irVersion", IrVersion.CURRENT);
        flat.put("id", ObjectId.newId().value());
        flat.put("kind", ObjectKind.OPERATION.code());
        flat.putNull("parentId");
        flat.put("orderKey", orderKey);
        flat.put("protocol", "http");
        flat.putObject("contract").put("method", "GET").put("path", path);
        flat.putObject("manual").put("summary", summary);
        return IrObjectMapper.fromFlat(flat);
    }

    /** schema 对象：payload={name, schema 子树}，与导入器的映射口径一致。 */
    private static IrObject schema(String orderKey, String name) {
        ObjectNode flat = MAPPER.createObjectNode();
        flat.put("irVersion", IrVersion.CURRENT);
        flat.put("id", ObjectId.newId().value());
        flat.put("kind", ObjectKind.SCHEMA.code());
        flat.putNull("parentId");
        flat.put("orderKey", orderKey);
        flat.put("name", name);
        flat.putObject("schema").put("type", "object");
        return IrObjectMapper.fromFlat(flat);
    }

    /** 以同一对象身份构建内容已变化的新版本，模拟客户端基于旧副本提交修改。 */
    private static IrObject withSameIdAndChangedPath(IrObject object, String newPath) {
        ObjectNode flat = MAPPER.createObjectNode();
        flat.put("irVersion", object.irVersion());
        flat.put("id", object.id().value());
        flat.put("kind", object.kind().code());
        if (object.parentId() == null) {
            flat.putNull("parentId");
        } else {
            flat.put("parentId", object.parentId().value());
        }
        flat.put("orderKey", object.orderKey());
        flat.put("protocol", "http");
        flat.putObject("contract").put("method", "GET").put("path", newPath);
        flat.putObject("manual").put("summary", ORDER_SUMMARY);
        return IrObjectMapper.fromFlat(flat);
    }

    /** 重查 object_head 活动对象与其当前摘要，用于独立核对根摘要。 */
    private Map<ObjectId, Sha256Digest> activeDigests(ObjectId projectId, ObjectId lineId) {
        Map<ObjectId, Sha256Digest> active = new HashMap<>();
        jdbc.query("SELECT h.object_id, v.digest FROM object_head h JOIN object_version v"
                        + " ON v.project_id = h.project_id AND v.line_id = h.line_id"
                        + " AND v.object_id = h.object_id AND v.rev = h.rev"
                        + " WHERE h.project_id = ? AND h.line_id = ? AND h.deleted = FALSE",
                rs -> {
                    active.put(ObjectId.fromBytes(rs.getBytes("object_id")),
                            new Sha256Digest(rs.getBytes("digest")));
                },
                projectId.toBytes(), lineId.toBytes());
        return active;
    }

    private ObjectHeadView headView(ObjectId projectId, ObjectId lineId, ObjectId objectId) {
        return jdbc.queryForObject("SELECT deleted, kind, title, method, route, order_key FROM object_head"
                        + " WHERE project_id = ? AND line_id = ? AND object_id = ?",
                (rs, rowNum) -> new ObjectHeadView(rs.getBoolean("deleted"), rs.getString("kind"),
                        rs.getString("title"), rs.getString("method"), rs.getString("route"),
                        rs.getBytes("order_key")),
                projectId.toBytes(), lineId.toBytes(), objectId.toBytes());
    }

    /** object_version 中扁平形态的 payload，独立核对落库内容。 */
    private JsonNode versionPayloadOrThrow(ObjectId projectId, ObjectId lineId, ObjectId objectId, long rev) {
        String payload = jdbc.queryForObject("SELECT payload FROM object_version"
                        + " WHERE project_id = ? AND line_id = ? AND object_id = ? AND rev = ?",
                String.class, projectId.toBytes(), lineId.toBytes(), objectId.toBytes(), rev);
        assertThat(payload).isNotBlank();
        try {
            return MAPPER.readTree(payload);
        } catch (Exception e) {
            throw new IllegalStateException("object_version.payload 不是合法 JSON", e);
        }
    }

    private OutboxView outboxView(ObjectId projectId, ObjectId lineId) {
        return jdbc.queryForObject("SELECT rev, type, state, attempt FROM outbox"
                        + " WHERE project_id = ? AND line_id = ?",
                (rs, rowNum) -> new OutboxView(rs.getLong("rev"), rs.getString("type"),
                        rs.getString("state"), rs.getInt("attempt")),
                projectId.toBytes(), lineId.toBytes());
    }

    private long changeSetCount(ObjectId projectId, ObjectId lineId) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM change_set WHERE project_id = ? AND line_id = ?",
                Long.class, projectId.toBytes(), lineId.toBytes());
        return count == null ? 0L : count;
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少环境变量 " + name + "（集成测试需要真实 MySQL 连接）");
        }
        return value;
    }

    /** object_head 投影行的测试视图。 */
    private record ObjectHeadView(boolean deleted, String kind, String title, String method,
                                  String route, byte[] orderKey) {
    }

    /** outbox 行的测试视图。 */
    private record OutboxView(long rev, String type, String state, int attempt) {
    }

    @Test
    void largeSnapshotMaintainsOrderAndRootAcrossDeletionAndRestore() {
        ObjectId project = ObjectId.newId(), line = ObjectId.newId();
        var ops = new java.util.ArrayList<ChangeOp>();
        for (int j = 0; j < 10001; j++) {
            ops.add(upsert(operation("same", "/item/" + j, "test")));
        }
        var first = store.apply(new ChangeCommand(project, line, ObjectId.newId(), UUID.randomUUID(),
                0, Sha256Digest.of(new byte[]{1}), ops));
        var objects = new java.util.ArrayList<>(store.loadPageAtRevision(project, line, 1, 0, 50));
        assertThat(objects).hasSize(50);
        var removed = ((ChangeOp.Upsert) ops.get(0)).object();
        store.apply(command(project, line, 1, delete(removed.id())));
        store.apply(command(project, line, 2, upsert(removed)));
        while (objects.size() < 10001) {
            var page = store.loadPageAtRevision(project, line, 1, objects.size(), 1000);
            assertThat(page).isNotEmpty();
            objects.addAll(page);
        }
        assertThat(objects).hasSize(10001).extracting(o -> o.id().value()).isSorted().doesNotHaveDuplicates();
        Map<ObjectId, Sha256Digest> digests = new java.util.HashMap<>();
        objects.forEach(o -> digests.put(o.id(), ObjectDigest.full(IrObject.of(
                o.kind(), o.id(), o.parentId(), o.orderKey(), o.payload()))));
        assertThat(ObjectDigest.root(digests)).isEqualTo(first.rootHash());
        assertThat(store.loadPageAtRevision(project, line, 2, 10000, 1)).isEmpty();
        assertThat(store.loadPageAtRevision(project, line, 3, 10000, 1)).hasSize(1);
        if ("true".equals(System.getenv("SF_BENCH"))) {
            try (var connection = new org.springframework.jdbc.datasource.SingleConnectionDataSource(
                    requireEnv(ENV_URL), requireEnv(ENV_USER), requireEnv(ENV_PASSWORD), true)) {
                jdbc = new JdbcTemplate(connection);
                var tx = new TransactionTemplate(new DataSourceTransactionManager(connection));
                measureWriteCost(new JdbcRevisionStore(jdbc, tx));
            }
        }
    }

    /** 在独占测试库复用一个连接，避免将连接握手和其他测试的 SQL 计入写事务。 */
    private void measureWriteCost(io.specferry.core.model.revision.RevisionStore measured) {
        var bean = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        for (int n : new int[]{100, 1000, 10000}) {
            ObjectId project = ObjectId.newId(), line = ObjectId.newId();
            var ops = new java.util.ArrayList<ChangeOp>();
            for (int j = 0; j < n; j++) {
                ops.add(upsert(operation("a100", "/entry/" + j, "sample")));
            }
            long rev = measured.apply(new ChangeCommand(project, line, ObjectId.newId(), UUID.randomUUID(),
                    0, Sha256Digest.of(new byte[]{1}), ops)).rev();
            var target = ((ChangeOp.Upsert) ops.get(0)).object();
            for (String mode : List.of("single", "noop", "batch100", "page50")) {
                double[] times = new double[20];
                long bytes = 0;
                long sql = sqlCount();
                long waits = lockWaits();
                for (int k = 0; k < times.length; k++) {
                    if (mode.equals("single")) {
                        target = IrObject.of(target.kind(), target.id(), null, "key" + k, target.payload());
                    }
                    var batch = new java.util.ArrayList<ChangeOp>();
                    if (mode.equals("batch100")) {
                        for (int j = 0; j < 100; j++) {
                            var o = ((ChangeOp.Upsert) ops.get(j)).object();
                            batch.add(upsert(IrObject.of(o.kind(), o.id(), null, "batch" + k, o.payload())));
                        }
                    } else {
                        batch.add(upsert(target));
                    }
                    var cmd = new ChangeCommand(project, line, ObjectId.newId(), UUID.randomUUID(), rev,
                            Sha256Digest.of(new byte[]{2}), batch);
                    long before = bean.getCurrentThreadAllocatedBytes();
                    long start = System.nanoTime();
                    if (mode.equals("page50")) {
                        assertThat(measured.loadPageAtRevision(project, line, rev, 0, 50)).hasSize(50);
                    } else {
                        rev = measured.apply(cmd).rev();
                    }
                    times[k] = (System.nanoTime() - start) / 1e6;
                    bytes += bean.getCurrentThreadAllocatedBytes() - before;
                }
                java.util.Arrays.sort(times);
                System.out.printf("BENCH %s n=%d %s p95Ms=%.2f avgMs=%.2f allocKiB=%d sql=%d waits=%d%n",
                        measured.getClass().getSimpleName(), n, mode, times[18],
                        java.util.Arrays.stream(times).average().orElseThrow(), bytes / 20480,
                        (sqlCount() - sql) / 20, lockWaits() - waits);
            }
        }
    }

    private long sqlCount() {
        return jdbc.queryForObject("SELECT SUM(COUNT_STAR) FROM performance_schema.events_statements_summary_by_digest WHERE SCHEMA_NAME=DATABASE()",Long.class);
    }

    private long lockWaits() {
        return jdbc.queryForObject("SELECT VARIABLE_VALUE FROM performance_schema.global_status WHERE VARIABLE_NAME='Innodb_row_lock_waits'",Long.class);
    }
}
