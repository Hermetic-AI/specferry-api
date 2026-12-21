package io.specferry.apps.agent.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.adapters.file.BaselineSnapshot;
import io.specferry.adapters.file.IrFileStore;
import io.specferry.adapters.file.LocalBaselineStore;
import io.specferry.adapters.file.WorkspaceMeta;
import io.specferry.adapters.git.GitCli;
import io.specferry.apps.agent.server.AgentServerClient;
import io.specferry.apps.agent.server.AgentServerException;
import io.specferry.core.model.CanonicalJson;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.IrObjectMapper;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.ChangeResult;
import io.specferry.core.model.sync.SyncBinding;
import io.specferry.core.model.sync.SyncConflictRecord;
import io.specferry.core.model.sync.SyncObjectChange;
import io.specferry.core.model.sync.SyncPlan;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link RealSyncEngine} 集成测试（docs/01 §5「同步协议与恢复」客户端侧、§6 验收向量）。
 *
 * <p>手写 fake {@link AgentServerClient}（无 Mockito 依赖）记录 plan/apply/ack 调用并按 ops
 * 独立重放对象集、自行计算根摘要（与服务端「不信任客户端 hash」同构，docs/01 §5.4）；
 * 文件仓、Git 与三方合并全部用真实实现（{@link IrFileStore}/{@link GitCli}/{@code ThreeWayMerge}），
 * 工作区落在 {@link TempDir}。Git 仓库带 {@code .gitignore} 忽略 {@code .specferry/}
 * （docs/01 §3），保证「已提交」状态可判定。
 *
 * <p>覆盖：未绑定、无仓库、脏树（拒绝与 dryRun 预览）、首次同步全量导出（apply/ff/ack/基线落盘）、
 * UP_TO_DATE 短路、§6 验收向量（本地改 path、远端改 summary）、双端改同字段冲突、远端删除、
 * 根摘要不一致回退、dryRun 不触碰、幂等重放仍 ff/ack、基线漂移要求重新 bind、
 * {@link AgentServerException} 原样上抛（CLI 按类别映射退出码）、损坏对象文件转 ERROR 报告。
 */
class RealSyncEngineTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 夹具 ID 全部为运行期生成的规范小写 UUID v4（ObjectId 校验版本位）。 */
    private static final String PROJECT_ID = UUID.randomUUID().toString();
    private static final String LINE_ID = UUID.randomUUID().toString();
    private static final String OP_A = UUID.randomUUID().toString();
    private static final String OP_B = UUID.randomUUID().toString();

    /** 与 RealSyncEngine 的摘要前缀展示约定一致（短 8，docs/01 §3）。 */
    private static final int DIGEST_PREFIX_CHARS = 8;

    /** .gitignore 内容：本机目录全部忽略（docs/01 §3「.specferry/local/ 全部忽略」）。 */
    private static final String GIT_IGNORE = ".specferry/\n";

    @TempDir
    Path tempDir;

    private final FakeClient fake = new FakeClient();

    /** 显式注入 Clock 的构造路径（另一条默认 systemUTC 的路径经 EngineFactory 覆盖）。 */
    private final RealSyncEngine engine = new RealSyncEngine(fake, Clock.systemUTC());

    // ------------------------------------------------------------------
    // 前置阻断（不触网）
    // ------------------------------------------------------------------

    @Test
    void notBound_returnsErrorBeforeContactingServer() throws IOException {
        Path workspace = tempDir.resolve("plain");
        Files.createDirectory(workspace);

        SyncReport report = engine.sync(workspace, EngineOptions.normal());

        assertThat(report.outcome()).isEqualTo(Outcome.ERROR);
        assertThat(report.appliedRev()).isEqualTo(-1);
        assertThat(report.messages()).singleElement().asString().contains("未绑定");
        assertThat(fake.planCalls).isEmpty();
        assertThat(fake.applyCalls).isEmpty();
        assertThat(fake.ackCalls).isEmpty();
    }

    @Test
    void noGitRepository_returnsBindHintBeforeContactingServer() throws IOException {
        Path workspace = newBoundWorkspace();

        SyncReport report = engine.sync(workspace, EngineOptions.normal());

        assertThat(report.outcome()).isEqualTo(Outcome.ERROR);
        assertThat(String.join("\n", report.messages())).contains("bind");
        assertThat(fake.planCalls).isEmpty();
        assertThat(fake.applyCalls).isEmpty();
    }

    @Test
    void dirtyTreeWithoutDryRun_requiresCommitBeforePlan() throws IOException {
        Path workspace = newBoundWorkspace();
        initRepo(workspace);
        commitObjects(workspace, operationFlat(OP_A, "/orders/{id}", "查询"));
        // 未提交的新对象 → 脏工作树（docs/01 §5.2：实际应用前要求提交）
        new IrFileStore(workspace)
                .materialize(List.of(IrObjectMapper.fromFlat(operationFlat(OP_B, "/orders/list", "列表"))));

        SyncReport report = engine.sync(workspace, EngineOptions.normal());

        assertThat(report.outcome()).isEqualTo(Outcome.ERROR);
        assertThat(String.join("\n", report.messages())).contains("提交");
        assertThat(fake.planCalls).isEmpty();
        assertThat(fake.applyCalls).isEmpty();
    }

    @Test
    void dirtyTreeWithDryRun_previewsMergedOpsWithoutApply() throws IOException {
        Path workspace = newBoundWorkspace();
        initRepo(workspace);
        String head = commitObjects(workspace, operationFlat(OP_A, "/orders/{id}", "查询"));
        saveBaseline(workspace, 5, 1, flatMap(operationFlat(OP_A, "/orders/{id}", "查询")));
        // 脏：新增未跟踪对象，dryRun 允许预览（docs/01 §5.2）
        new IrFileStore(workspace)
                .materialize(List.of(IrObjectMapper.fromFlat(operationFlat(OP_B, "/orders/list", "列表"))));
        fake.nextPlan = planOf(1, 2, 5, changeOf(operationFlat(OP_A, "/orders/{id}", "远端新说明")));

        SyncReport report = engine.sync(workspace, EngineOptions.preview());

        assertThat(report.outcome()).isEqualTo(Outcome.UPDATED);
        assertThat(report.appliedRev()).isEqualTo(-1);
        assertThat(report.localHead()).isEqualTo(head);
        assertThat(String.join("\n", report.messages()))
                .contains("预览").contains("未提交").contains("2");
        assertThat(fake.applyCalls).isEmpty();
        assertThat(fake.ackCalls).isEmpty();
    }

    // ------------------------------------------------------------------
    // 正常闭环
    // ------------------------------------------------------------------

    @Test
    void firstSync_appliesFullExportFastForwardsAndAcks() throws IOException {
        Path workspace = newBoundWorkspace();
        String initialHead = initRepo(workspace);
        fake.nextPlan = planOf(0, 1, 0,
                changeOf(operationFlat(OP_A, "/orders/{id}", "查询")),
                changeOf(operationFlat(OP_B, "/orders/list", "列表")));

        SyncReport report = engine.sync(workspace, EngineOptions.normal());

        assertThat(report.outcome()).isEqualTo(Outcome.UPDATED);
        assertThat(report.remoteRev()).isEqualTo(1);
        assertThat(report.appliedRev()).isEqualTo(2);
        assertThat(report.conflicts()).isEmpty();

        // fake 断言：apply 收到 2 个 Upsert、expectedRev=R、runId 非空、协议参数逐项正确
        assertThat(fake.planCalls).hasSize(1);
        assertThat(fake.applyCalls).hasSize(1);
        ApplyCall apply = fake.applyCalls.get(0);
        assertThat(apply.baseRev()).isZero();
        assertThat(apply.expectedRev()).isEqualTo(1);
        assertThat(apply.planToken()).isEqualTo("plan-token-0-1");
        assertThat(apply.generation()).isZero();
        assertThat(apply.localHead()).isEqualTo(initialHead);
        assertThat(apply.runId()).isNotNull();
        assertThat(apply.conflicts()).isEmpty();
        assertThat(apply.ops()).hasSize(2);
        assertThat(apply.ops()).allSatisfy(op -> assertThat(op).isInstanceOf(ChangeOp.Upsert.class));

        // ff 后主仓 HEAD 推进、文件内容 = 远端
        GitCli git = new GitCli(workspace);
        String candidate = git.head().orElseThrow();
        assertThat(candidate).isNotEqualTo(initialHead);
        assertThat(report.localHead()).isEqualTo(candidate);

        // ack 调用参数 (runId, C, V, S)：runId 与 apply 一致、rootHash 即 fake 独立计算的根摘要
        assertThat(fake.ackCalls).hasSize(1);
        AckCall ack = fake.ackCalls.get(0);
        assertThat(ack.runId()).isEqualTo(apply.runId());
        assertThat(ack.resultHead()).isEqualTo(candidate);
        assertThat(ack.rev()).isEqualTo(2);
        assertThat(ack.rootHash()).isEqualTo(fake.serverRootDigest(false));

        assertThat(FlatObjects.canonEquals(scannedFlat(workspace),
                flatMap(operationFlat(OP_A, "/orders/{id}", "查询"),
                        operationFlat(OP_B, "/orders/list", "列表")))).isTrue();

        // 基线落盘：generation/baseRev 与 ack 返回一致，payloads 即合并结果
        BaselineSnapshot snapshot = loadBaseline(workspace);
        assertThat(snapshot.generation()).isEqualTo(1);
        assertThat(snapshot.baseRev()).isEqualTo(2);
        assertThat(FlatObjects.canonEquals(snapshot.payloads(), scannedFlat(workspace))).isTrue();
    }

    @Test
    void upToDate_skipsApplyAckAndFastForward() throws IOException {
        Path workspace = newBoundWorkspace();
        initRepo(workspace);
        String head = commitObjects(workspace, operationFlat(OP_A, "/orders/{id}", "查询"));
        saveBaseline(workspace, 5, 1, flatMap(operationFlat(OP_A, "/orders/{id}", "查询")));
        fake.nextPlan = planOf(1, 1, 5);

        SyncReport report = engine.sync(workspace, EngineOptions.normal());

        assertThat(report.outcome()).isEqualTo(Outcome.UP_TO_DATE);
        assertThat(report.remoteRev()).isEqualTo(1);
        assertThat(report.appliedRev()).isEqualTo(-1);
        assertThat(fake.applyCalls).isEmpty();
        assertThat(fake.ackCalls).isEmpty();
        assertThat(new GitCli(workspace).head()).contains(head);
        assertThat(loadBaseline(workspace).baseRev()).isEqualTo(1);
    }

    @Test
    void acceptanceVector_localPathRemoteSummary_mergeWithoutConflict() throws IOException {
        // docs/01 §6 验收向量（客户端版）：B=40，本地把 path 改成 /v2/orders/{id}，
        // 远端 R=41 把 summary 改成「按编号查询」→ 无冲突合并
        Path workspace = newBoundWorkspace();
        initRepo(workspace);
        commitObjects(workspace, operationFlat(OP_A, "/v2/orders/{id}", "查询"));
        saveBaseline(workspace, 7, 40, flatMap(operationFlat(OP_A, "/orders/{id}", "查询")));
        fake.nextPlan = planOf(40, 41, 7, changeOf(operationFlat(OP_A, "/orders/{id}", "按编号查询")));

        SyncReport report = engine.sync(workspace, EngineOptions.normal());

        assertThat(report.outcome()).isEqualTo(Outcome.UPDATED);
        assertThat(report.conflicts()).isEmpty();
        assertThat(report.appliedRev()).isEqualTo(42);
        assertThat(fake.applyCalls).hasSize(1);
        assertThat(fake.applyCalls.get(0).ops()).hasSize(1);
        ChangeOp op = fake.applyCalls.get(0).ops().get(0);
        assertThat(op).isInstanceOf(ChangeOp.Upsert.class);
        ObjectNode payload = ((ChangeOp.Upsert) op).object().payload();
        assertThat(payload.path("contract").path("path").textValue()).isEqualTo("/v2/orders/{id}");
        assertThat(payload.path("manual").path("summary").textValue()).isEqualTo("按编号查询");
        assertThat(new IrFileStore(workspace).scan()).containsKey(id(OP_A));
    }

    // ------------------------------------------------------------------
    // 冲突与删除
    // ------------------------------------------------------------------

    @Test
    void conflictBothEditSameField_blocksWithoutApplyOrLocalChange() throws IOException {
        Path workspace = newBoundWorkspace();
        initRepo(workspace);
        String head = commitObjects(workspace, operationFlat(OP_A, "/local-only", "查询"));
        saveBaseline(workspace, 7, 40, flatMap(operationFlat(OP_A, "/orders/{id}", "查询")));
        fake.nextPlan = planOf(40, 41, 7, changeOf(operationFlat(OP_A, "/remote-only", "查询")));

        SyncReport report = engine.sync(workspace, EngineOptions.normal());

        assertThat(report.outcome()).isEqualTo(Outcome.CONFLICTS);
        assertThat(report.remoteRev()).isEqualTo(41);
        assertThat(report.appliedRev()).isEqualTo(-1);
        assertThat(report.conflicts()).hasSize(1);
        ConflictReport conflict = report.conflicts().get(0);
        assertThat(conflict.objectId()).isEqualTo(OP_A);
        assertThat(conflict.pointer()).isEqualTo("/contract/path");
        assertThat(conflict.hint())
                .contains("base=" + digestPrefix(operationFlat(OP_A, "/orders/{id}", "查询")))
                .contains("local=" + digestPrefix(operationFlat(OP_A, "/local-only", "查询")))
                .contains("remote=" + digestPrefix(operationFlat(OP_A, "/remote-only", "查询")));
        assertThat(fake.applyCalls).isEmpty();
        assertThat(fake.ackCalls).isEmpty();
        assertThat(new GitCli(workspace).head()).contains(head);
    }

    @Test
    void remoteDelete_emitsDeleteOpRemovesFileAndClearsBaseline() throws IOException {
        Path workspace = newBoundWorkspace();
        initRepo(workspace);
        commitObjects(workspace, operationFlat(OP_A, "/orders/{id}", "查询"));
        saveBaseline(workspace, 1, 1, flatMap(operationFlat(OP_A, "/orders/{id}", "查询")));
        fake.nextPlan = planOf(1, 2, 1, tombstoneOf(operationFlat(OP_A, "/orders/{id}", "查询")));
        fake.forcedRev = 2;

        SyncReport report = engine.sync(workspace, EngineOptions.normal());

        assertThat(report.outcome()).isEqualTo(Outcome.UPDATED);
        assertThat(report.appliedRev()).isEqualTo(2);
        assertThat(fake.applyCalls.get(0).ops()).hasSize(1);
        assertThat(fake.applyCalls.get(0).ops().get(0)).isInstanceOf(ChangeOp.Delete.class);
        assertThat(((ChangeOp.Delete) fake.applyCalls.get(0).ops().get(0)).objectId())
                .isEqualTo(id(OP_A));
        assertThat(new IrFileStore(workspace).scan()).isEmpty();
        BaselineSnapshot snapshot = loadBaseline(workspace);
        assertThat(snapshot.payloads()).isEmpty();
        assertThat(snapshot.baseRev()).isEqualTo(2);
    }

    // ------------------------------------------------------------------
    // 失败路径
    // ------------------------------------------------------------------

    @Test
    void rootHashMismatch_returnsErrorWithoutAckOrFastForward() throws IOException {
        Path workspace = newBoundWorkspace();
        String head = initRepo(workspace);
        fake.nextPlan = planOf(0, 1, 0, changeOf(operationFlat(OP_A, "/orders/{id}", "查询")));
        fake.corruptRootHash = true;

        SyncReport report = engine.sync(workspace, EngineOptions.normal());

        assertThat(report.outcome()).isEqualTo(Outcome.ERROR);
        assertThat(String.join("\n", report.messages())).contains("根摘要").contains("重新 sync");
        assertThat(fake.applyCalls).hasSize(1);
        assertThat(fake.ackCalls).isEmpty();
        assertThat(new GitCli(workspace).head()).contains(head);
        assertThat(new LocalBaselineStore(new IrFileStore(workspace).localDir()).load()).isEmpty();
    }

    @Test
    void dryRun_reportsPreviewWithoutTouchingServerOrWorkspace() throws IOException {
        Path workspace = newBoundWorkspace();
        String head = initRepo(workspace);
        fake.nextPlan = planOf(0, 1, 0,
                changeOf(operationFlat(OP_A, "/orders/{id}", "查询")),
                changeOf(operationFlat(OP_B, "/orders/list", "列表")));

        SyncReport report = engine.sync(workspace, EngineOptions.preview());

        assertThat(report.outcome()).isEqualTo(Outcome.UPDATED);
        assertThat(report.appliedRev()).isEqualTo(-1);
        assertThat(String.join("\n", report.messages()))
                .contains("预览").contains("未提交").contains("2");
        assertThat(fake.applyCalls).isEmpty();
        assertThat(fake.ackCalls).isEmpty();
        assertThat(new GitCli(workspace).head()).contains(head);
        assertThat(new IrFileStore(workspace).scan()).isEmpty();
    }

    @Test
    void replayResult_stillFastForwardsAndAcks() throws IOException {
        Path workspace = newBoundWorkspace();
        initRepo(workspace);
        String head = commitObjects(workspace, operationFlat(OP_A, "/orders/{id}", "查询"));
        saveBaseline(workspace, 7, 40, flatMap(operationFlat(OP_A, "/orders/{id}", "查询")));
        fake.nextPlan = planOf(40, 41, 7, changeOf(operationFlat(OP_A, "/orders/{id}", "按编号查询")));
        fake.replay = true;
        fake.forcedRev = 41;

        SyncReport report = engine.sync(workspace, EngineOptions.normal());

        assertThat(report.outcome()).isEqualTo(Outcome.UPDATED);
        assertThat(report.appliedRev()).isEqualTo(41);
        assertThat(String.join("\n", report.messages())).contains("重放");
        assertThat(fake.ackCalls).hasSize(1);
        assertThat(fake.ackCalls.get(0).rev()).isEqualTo(41);
        assertThat(new GitCli(workspace).head())
                .hasValueSatisfying(actual -> assertThat(actual).isNotEqualTo(head));
        assertThat(loadBaseline(workspace).baseRev()).isEqualTo(41);
    }

    @Test
    void baselineDrift_rejectsWithRebindHintBeforeMerging() throws IOException {
        Path workspace = newBoundWorkspace();
        initRepo(workspace);
        commitObjects(workspace, operationFlat(OP_A, "/orders/{id}", "查询"));
        saveBaseline(workspace, 7, 39, flatMap(operationFlat(OP_A, "/orders/{id}", "查询")));
        fake.nextPlan = planOf(40, 41, 7, changeOf(operationFlat(OP_A, "/orders/{id}", "按编号查询")));

        SyncReport report = engine.sync(workspace, EngineOptions.normal());

        assertThat(report.outcome()).isEqualTo(Outcome.ERROR);
        assertThat(String.join("\n", report.messages())).contains("重新 bind");
        assertThat(fake.planCalls).hasSize(1);
        assertThat(fake.applyCalls).isEmpty();
        assertThat(fake.ackCalls).isEmpty();
    }

    @Test
    void agentServerException_propagatesForCliExitCodeMapping() throws IOException {
        Path workspace = newBoundWorkspace();
        initRepo(workspace);
        fake.onPlan = new AgentServerException(AgentServerException.Kind.AUTH, "登录已过期或未登录");

        // CLI（AgentCommands.sync）按异常类别映射退出码（AUTH/NETWORK → 3、PROTOCOL → 1）；
        // 引擎必须原样上抛而不是吞成 ERROR 报告（与 CLI 行为一致，见 RealSyncEngine Javadoc）
        assertThatThrownBy(() -> engine.sync(workspace, EngineOptions.normal()))
                .isInstanceOfSatisfying(AgentServerException.class,
                        thrown -> assertThat(thrown.kind()).isEqualTo(AgentServerException.Kind.AUTH))
                .hasMessage("登录已过期或未登录");
    }

    @Test
    void corruptedObjectFile_returnsErrorReportInsteadOfThrowing() throws IOException {
        Path workspace = newBoundWorkspace();
        initRepo(workspace);
        Files.writeString(workspace.resolve("broken.yaml"), "{unterminated: [1, 2",
                StandardCharsets.UTF_8);
        new GitCli(workspace).commitAll("test: broken object file");
        fake.nextPlan = planOf(0, 1, 0, changeOf(operationFlat(OP_A, "/orders/{id}", "查询")));

        SyncReport report = engine.sync(workspace, EngineOptions.normal());

        assertThat(report.outcome()).isEqualTo(Outcome.ERROR);
        assertThat(report.messages().get(0)).startsWith("同步失败");
        assertThat(fake.planCalls).hasSize(1);
        assertThat(fake.applyCalls).isEmpty();
    }

    // ------------------------------------------------------------------
    // 工作区与断言辅助
    // ------------------------------------------------------------------

    /** 建立已绑定的工作区：.gitignore + specferry.yaml + .specferry/local/workspace.json。 */
    private Path newBoundWorkspace() throws IOException {
        Path workspace = tempDir.resolve("ws");
        Files.createDirectory(workspace);
        Files.writeString(workspace.resolve(".gitignore"), GIT_IGNORE, StandardCharsets.UTF_8);
        new IrFileStore(workspace)
                .writeWorkspaceMeta(new WorkspaceMeta(id(PROJECT_ID), id(LINE_ID), "main", null));
        return workspace;
    }

    /** git init + 缺省身份 + 首次提交；返回 HEAD。 */
    private String initRepo(Path workspace) {
        GitCli git = new GitCli(workspace);
        git.init();
        git.ensureLocalIdentity();
        git.commitAll("test: init workspace");
        return git.head().orElseThrow();
    }

    /** materialize 对象并提交；返回提交后的 HEAD。 */
    private String commitObjects(Path workspace, ObjectNode... flats) throws IOException {
        List<IrObject> objects = new ArrayList<>(flats.length);
        for (ObjectNode flat : flats) {
            objects.add(IrObjectMapper.fromFlat(flat));
        }
        new IrFileStore(workspace).materialize(objects);
        GitCli git = new GitCli(workspace);
        git.commitAll("test: commit objects");
        return git.head().orElseThrow();
    }

    /** 写本地基线快照（docs/01 §3 baseline.json）。 */
    private void saveBaseline(Path workspace, long generation, long baseRev,
            Map<ObjectId, ObjectNode> payloads) throws IOException {
        new LocalBaselineStore(new IrFileStore(workspace).localDir())
                .save(new BaselineSnapshot(generation, baseRev, payloads));
    }

    /** 读本地基线快照（测试场景必存在）。 */
    private BaselineSnapshot loadBaseline(Path workspace) throws IOException {
        return new LocalBaselineStore(new IrFileStore(workspace).localDir()).load().orElseThrow();
    }

    /** 扫描工作区并转成扁平映射（与引擎的本地映射同构）。 */
    private Map<ObjectId, ObjectNode> scannedFlat(Path workspace) throws IOException {
        Map<ObjectId, ObjectNode> map = new LinkedHashMap<>();
        for (IrObject object : new IrFileStore(workspace).scan().values()) {
            map.put(object.id(), FlatObjects.toFlat(object));
        }
        return map;
    }

    /** 扁平 operation 夹具：GET {path}，manual.summary={summary}（docs/01 §6 向量形态）。 */
    private static ObjectNode operationFlat(String objectId, String path, String summary) {
        ObjectNode flat = MAPPER.createObjectNode();
        flat.put("irVersion", 1);
        flat.put("id", objectId);
        flat.put("kind", "operation");
        flat.putNull("parentId");
        flat.put("orderKey", "a100");
        flat.put("protocol", "http");
        flat.put("name", "get-order");
        flat.putObject("contract").put("method", "GET").put("path", path);
        flat.putObject("manual").put("summary", summary);
        return flat;
    }

    /** 对象 ID → 扁平 JSON 映射。 */
    private static Map<ObjectId, ObjectNode> flatMap(ObjectNode... flats) {
        Map<ObjectId, ObjectNode> map = new LinkedHashMap<>();
        for (ObjectNode flat : flats) {
            map.put(new ObjectId(flat.get("id").textValue()), flat);
        }
        return map;
    }

    /** 活动差量项（digest 按规范化内容计算，引擎不校验该字段，仅保持同构）。 */
    private static SyncObjectChange changeOf(ObjectNode flat) {
        IrObject object = IrObjectMapper.fromFlat(flat);
        return SyncObjectChange.of(object.id(), object.kind(), object.parentId(),
                object.orderKey(), ObjectDigest.full(object), flat);
    }

    /** 墓碑差量项（payload 必为 null，digest 为墓碑摘要）。 */
    private static SyncObjectChange tombstoneOf(ObjectNode flat) {
        IrObject object = IrObjectMapper.fromFlat(flat);
        return SyncObjectChange.tombstone(object.id(), object.kind(), object.parentId(),
                object.orderKey(), ObjectDigest.tombstone());
    }

    /** 构造同步计划（baseRoot/remoteRoot 引擎不校验，占位为空线根摘要）。 */
    private static SyncPlan planOf(long baseRev, long remoteRev, long generation,
            SyncObjectChange... changes) {
        return new SyncPlan("plan-token-" + baseRev + "-" + remoteRev, baseRev,
                ObjectDigest.emptyRoot(), remoteRev, ObjectDigest.emptyRoot(),
                List.of(changes), generation, null);
    }

    /** 摘要短形式：扁平 payload 规范化 SHA-256 的前 8 位（与引擎 hint 约定一致）。 */
    private static String digestPrefix(ObjectNode flat) {
        return Sha256Digest.of(CanonicalJson.canonicalize(flat))
                .toHex().substring(0, DIGEST_PREFIX_CHARS);
    }

    private static ObjectId id(String value) {
        return ObjectId.of(value);
    }

    // ------------------------------------------------------------------
    // fake 服务端客户端：记录调用，按 ops 独立重放并自算根摘要
    // ------------------------------------------------------------------

    /** apply 调用记录（协议参数逐项可断言）。 */
    private record ApplyCall(UUID runId, long baseRev, long expectedRev, String planToken,
            long generation, String localHead, List<ChangeOp> ops,
            List<SyncConflictRecord> conflicts) {
    }

    /** ack 调用记录（runId, C, V, S）。 */
    private record AckCall(UUID runId, String resultHead, long rev, Sha256Digest rootHash) {
    }

    /**
     * 手写 fake：无 Mockito 依赖。apply 按收到的 ops 重放对象集并独立计算根摘要
     * （服务端「不信任客户端 hash」的同构行为，docs/01 §5.4），可注入异常、错误摘要与重放。
     */
    private static final class FakeClient implements AgentServerClient {

        final Map<ObjectId, IrObject> serverObjects = new LinkedHashMap<>();
        final List<SyncPlan> planCalls = new ArrayList<>();
        final List<ApplyCall> applyCalls = new ArrayList<>();
        final List<AckCall> ackCalls = new ArrayList<>();

        SyncPlan nextPlan;
        AgentServerException onPlan;
        AgentServerException onApply;
        AgentServerException onAck;
        boolean corruptRootHash;
        boolean replay;
        long forcedRev = -1;

        @Override
        public void login(String username, String password) {
            // 引擎不调用 login（会话由 CLI 建立），保持空
        }

        @Override
        public SyncBinding bind(ObjectId projectId, ObjectId lineId, String ref, String subdir) {
            throw new UnsupportedOperationException("同步引擎不调用 bind");
        }

        @Override
        public SyncPlan plan(ObjectId projectId, ObjectId lineId) {
            planCalls.add(nextPlan);
            if (onPlan != null) {
                throw onPlan;
            }
            if (nextPlan == null) {
                throw new IllegalStateException("fake 未配置 nextPlan");
            }
            return nextPlan;
        }

        @Override
        public ChangeResult apply(ObjectId projectId, ObjectId lineId, UUID runId, long baseRev,
                long expectedRev, String planToken, long generation, String localHead,
                List<ChangeOp> ops, List<SyncConflictRecord> conflicts) {
            applyCalls.add(new ApplyCall(runId, baseRev, expectedRev, planToken, generation,
                    localHead, List.copyOf(ops), List.copyOf(conflicts)));
            if (onApply != null) {
                throw onApply;
            }
            for (ChangeOp op : ops) {
                if (op instanceof ChangeOp.Upsert upsert) {
                    serverObjects.put(upsert.object().id(), upsert.object());
                } else if (op instanceof ChangeOp.Delete delete) {
                    serverObjects.remove(delete.objectId());
                }
            }
            long rev = forcedRev >= 0 ? forcedRev : expectedRev + 1;
            return new ChangeResult(rev, serverRootDigest(corruptRootHash), replay);
        }

        @Override
        public SyncBinding ack(UUID runId, String resultHead, long rev, Sha256Digest rootHash) {
            ackCalls.add(new AckCall(runId, resultHead, rev, rootHash));
            if (onAck != null) {
                throw onAck;
            }
            return new SyncBinding(id(PROJECT_ID), id(LINE_ID), "refs/heads/main", "",
                    rev, resultHead, rootHash, nextPlan.generation() + 1);
        }

        @Override
        public void close() {
            // 无资源
        }

        /** 服务端对象集当前根摘要（可注入错误值验证客户端核对）。 */
        Sha256Digest serverRootDigest(boolean corrupt) {
            if (corrupt) {
                return Sha256Digest.of("corrupted-root".getBytes(StandardCharsets.UTF_8));
            }
            Map<ObjectId, Sha256Digest> digests = new LinkedHashMap<>();
            serverObjects.forEach((objectId, object) -> digests.put(objectId, ObjectDigest.full(object)));
            return ObjectDigest.root(digests);
        }
    }
}
