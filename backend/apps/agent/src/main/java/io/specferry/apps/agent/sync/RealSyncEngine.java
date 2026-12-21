package io.specferry.apps.agent.sync;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.adapters.file.BaselineSnapshot;
import io.specferry.adapters.file.IrFileStore;
import io.specferry.adapters.file.LocalBaselineStore;
import io.specferry.adapters.file.WorkspaceMeta;
import io.specferry.adapters.git.GitCli;
import io.specferry.adapters.git.GitCommandException;
import io.specferry.apps.agent.server.AgentServerClient;
import io.specferry.apps.agent.server.AgentServerException;
import io.specferry.core.merge.MergeConflict;
import io.specferry.core.merge.MergeResult;
import io.specferry.core.merge.ThreeWayMerge;
import io.specferry.core.model.CanonicalJson;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.IrObjectMapper;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.ChangeResult;
import io.specferry.core.model.sync.SyncObjectChange;
import io.specferry.core.model.sync.SyncPlan;
import io.specferry.core.model.sync.SyncBinding;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * 本机同步引擎的默认实现（docs/01 §5「同步协议与恢复」客户端侧）。
 *
 * <p>执行序列（每一步都有对应的报告或异常出口，全程不把凭据或工作区绝对路径之外的敏感信息写进报告）：
 *
 * <ol>
 *   <li><b>绑定游标</b>：{@link IrFileStore#readWorkspaceMeta()} 缺失 → ERROR「未绑定，请先 bind」；</li>
 *   <li><b>Git 前置</b>：{@link GitCli#head()} 无仓库（非仓库目录抛 {@link GitCommandException}）
 *       或仓库尚无提交（empty）→ ERROR「先 bind 初始化仓库并提交」；非 dryRun 且
 *       {@link GitCli#isClean()} 为假 → ERROR「本地有未提交修改，请先提交」。docs/01 §5.2
 *       「脏工作树可预览，实际应用前要求提交」——dryRun 允许脏树继续走合并预览；</li>
 *   <li><b>plan</b>：{@link AgentServerClient#plan} 冻结远端水位 R 与 B→R 差量（docs/01 §5.2）；</li>
 *   <li><b>基线映射</b>：{@link LocalBaselineStore#load()} 存在且 baseRev 与 plan.baseRev 一致
 *       → 取其 payloads 为基线 B；存在但不一致 → ERROR「本地基线与远端基线不一致（服务端可能
 *       从备份恢复），请重新 bind」（docs/01 §5 表格「基线过期、服务从旧备份恢复」，不提交任何变更）；
 *       缺失 → 空基线（首绑定期，plan 的 changes 即全量导出）；</li>
 *   <li><b>两侧映射</b>：本地 = {@link IrFileStore#scan()} 经扁平重建（{@link FlatObjects#toFlat}）；
 *       远端 = 基线深拷贝 ⊕ plan.changes（{@link SyncObjectChange} deleted=false 覆盖写入、
 *       true 删除）；</li>
 *   <li><b>三方合并</b>：{@link ThreeWayMerge#mergeObjects}（docs/01 §6）；冲突非空 →
 *       CONFLICTS 报告（逐条转 {@link ConflictReport}，hint 含基线/本地/远端摘要短形式），
 *       <b>不 apply、不动本地</b>；</li>
 *   <li><b>组 ops</b>：removed =（local.keys ∪ remote.keys）− merged.keys →
 *       {@link ChangeOp.Delete}；merged 每项 → {@link ChangeOp.Upsert}（{@code ifDigest=null}）；
 *       expectedRoot = {@link ObjectDigest#root}（merged 为空取 {@link ObjectDigest#emptyRoot()}）；</li>
 *   <li><b>UP_TO_DATE 判定</b>：merged 与 remote、merged 与 local 均逐对象 canonical 相等
 *       → UP_TO_DATE 报告（不 apply / 不 ff / 不 ack）；dryRun 且有变更 → UPDATED 预览报告
 *       （appliedRev=-1，messages 首条注明「预览：未提交」并给出将提交的 ops 数），不执行后续步骤；</li>
 *   <li><b>候选提交 C</b>（docs/01 §5.3「隔离 worktree」）：{@code Files.createTempDirectory} →
 *       {@code git worktree add <wt> H} → 在 wt 内 materialize merged、remove removed、重写
 *       specferry.yaml（projectId 元数据可提交；随 {@code writeWorkspaceMeta} 一并写出的本机绑定
 *       游标属 .specferry/local/，docs/01 §3 全部忽略，写完即从候选提交中删除）→ 有差异则
 *       {@code commitAll("specferry: sync base B → R")} → C = rev-parse HEAD；finally 移除
 *       worktree（尽力清理，失败不掩盖原始异常）；</li>
 *   <li><b>apply</b>：{@link AgentServerClient#apply}(projectId, lineId, runId=UUID, B, R,
 *       planToken, generation, H, ops, conflicts=空) → 返回根摘要 S ≠ expectedRoot →
 *       ERROR「服务端根摘要与本地合并结果不一致，已回退提交计划；请重新 sync」
 *       （主仓未动，可直接重试，docs/01 §5.4 服务端不信任客户端 hash 的对称校验）；</li>
 *   <li><b>本地生效</b>（docs/01 §5.5）：复核主仓 {@link GitCli#isClean()} 且 HEAD 仍为 H →
 *       {@link GitCli#mergeFfOnly}(C)（失败 → ERROR 含 git 摘要；replay=true 同样走 ff——
 *       本地落后于服务端时把 M 落到本地）；</li>
 *   <li><b>ack 与基线推进</b>：{@link AgentServerClient#ack}(runId, C, V, S) → 以返回绑定写
 *       {@link BaselineSnapshot}(generation, baseRev, merged 扁平 payloads) →
 *       UPDATED 报告（appliedRev=V，messages 含 base/R/V 概要与根摘要前缀）。</li>
 * </ol>
 *
 * <p><b>异常映射（与 CLI 的契约契合）</b>：{@code AgentCommands.sync} 同时处理「报告」与「异常」
 * 两条通道——{@link AgentServerException} 由 CLI 按类别映射退出码（AUTH/NETWORK → 3、
 * PROTOCOL → 1，docs/03 §1.1），报告按 {@link Outcome} 映射（ERROR → 1）。引擎若把
 * AgentServerException 吞成 ERROR 报告，授权/网络失败会被降级为退出码 1，改变 CLI 行为；
 * 故本实现<b>原样上抛 AgentServerException</b>，仅把其余 IOException 与 RuntimeException
 * 转为 ERROR 报告（不抛出），原因保留在 messages 首条「同步失败：&lt;原因&gt;」。
 *
 * <p>构造注入 {@link AgentServerClient} 与 {@link Clock}；{@code Clock} 供后续 run journal 与
 * 诊断计时使用（docs/01 §5 表格「apply 超时或客户端崩溃」的本地恢复日志，P0 暂不落盘）。
 */
public final class RealSyncEngine implements SyncEngine {

    /** appliedRev 哨兵：未提交（与 SyncReport 的 NOT_APPLIED 约定一致）。 */
    private static final long NOT_APPLIED = -1L;

    /** plan 之前失败时报告携带的远端水位哨兵（「尚不可知」与未提交哨兵同值）。 */
    private static final long REV_UNKNOWN = -1L;

    /** 临时隔离 worktree 的目录名前缀（docs/01 §5.3）。 */
    private static final String TEMP_WORKTREE_PREFIX = "specferry-wt-";

    /** 候选提交写入的忽略规则与本机游标路径（docs/01 §3「.specferry/local/ 全部忽略」）。 */
    private static final String LOCAL_GITIGNORE_NAME = ".gitignore";
    private static final String LOCAL_GITIGNORE_CONTENT = ".specferry/\n";
    private static final String LOCAL_META_PATH = ".specferry";

    /** 候选提交信息：base 推进来源与目标（docs/01 §5.3「在临时 worktree 基于 H 生成 C」）。 */
    private static final String COMMIT_MESSAGE_PREFIX = "specferry: sync base ";
    private static final String COMMIT_MESSAGE_ARROW = " → ";

    /** 面向人摘要里的摘要十六进制前缀长度（与文件名「短 8」惯例一致，docs/01 §3）。 */
    private static final int DIGEST_PREFIX_CHARS = 8;

    /** 冲突 hint 中「该侧缺席」的展示词（docs/01 §6 缺失与显式 null 分开）。 */
    private static final String ABSENT_LABEL = "缺席";

    /** 摘要前缀后的省略号（仅展示用途）。 */
    private static final String DIGEST_ELLIPSIS = "…";

    private static final String MESSAGE_NOT_BOUND =
            "未绑定，请先 bind（缺少工作区绑定游标 specferry.yaml 与 .specferry/local/workspace.json）";
    private static final String MESSAGE_NEED_REPO_AND_COMMIT =
            "先 bind 初始化仓库并提交（尚无 Git 仓库或仓库尚无提交）";
    private static final String MESSAGE_DIRTY_TREE =
            "本地有未提交修改，请先提交（docs/01 §5.2：脏工作树可预览，实际应用前要求提交；预览请加 --dry-run）";
    private static final String MESSAGE_BASELINE_DRIFT =
            "本地基线与远端基线不一致（服务端可能从备份恢复），请重新 bind";
    private static final String MESSAGE_UP_TO_DATE_PREFIX = "本地与远端一致，无需变更（远端水位 rev=";
    private static final String MESSAGE_UP_TO_DATE_SUFFIX = "）";
    private static final String MESSAGE_PREVIEW_PREFIX = "预览：未提交（dry-run），";
    private static final String MESSAGE_CONFLICTS_PREFIX = "检测到 ";
    private static final String MESSAGE_CONFLICTS_SUFFIX =
            " 处冲突，未向服务端提交任何变更；解决后重跑 sync";
    private static final String MESSAGE_ROOT_MISMATCH =
            "服务端根摘要与本地合并结果不一致，已回退提交计划；请重新 sync";
    private static final String MESSAGE_RECHECK_FAILED =
            "本地仓库状态已变化（存在未提交修改或 HEAD 已移动），本次未生效；请检查后重跑 sync";
    private static final String MESSAGE_FF_FAILED_PREFIX = "快进到候选提交失败：";
    private static final String MESSAGE_SYNC_FAILED_PREFIX = "同步失败：";

    private static final String MESSAGE_APPLIED_PREFIX = "同步完成：基线 rev=";
    private static final String MESSAGE_APPLIED_REMOTE = "，远端水位 rev=";
    private static final String MESSAGE_APPLIED_REV = "，服务端生效 rev=";
    private static final String MESSAGE_APPLIED_OPS_SEPARATOR = "，";
    private static final String MESSAGE_REPLAY_SUFFIX = "（服务端幂等重放）";
    private static final String MESSAGE_FF_DONE_PREFIX = "本地 HEAD 已快进到 ";
    private static final String MESSAGE_ROOT_PREFIX = "，根摘要 ";

    private static final String MESSAGE_CONFLICT_HINT_PREFIX = "三方不一致（docs/01 §6）：base=";
    private static final String MESSAGE_CONFLICT_HINT_LOCAL = " local=";
    private static final String MESSAGE_CONFLICT_HINT_REMOTE = " remote=";
    private static final String MESSAGE_CONFLICT_HINT_SUFFIX =
            "；冲突处保留基线值预览，人工解决后重跑 sync";

    private final AgentServerClient client;

    /** 预留：run journal 与诊断计时（P0 不落盘，见类 Javadoc「异常映射」前的执行序列）。 */
    private final Clock clock;

    /**
     * 以系统 UTC 时钟构造引擎（docs/01 §5 客户端侧）。
     *
     * @param client 服务端客户端（引擎经它执行 plan/apply/ack）
     */
    public RealSyncEngine(AgentServerClient client) {
        this(client, Clock.systemUTC());
    }

    /**
     * 以显式时钟构造引擎（测试可注入固定时钟）。
     *
     * @param client 服务端客户端（引擎经它执行 plan/apply/ack）
     * @param clock  时钟（预留，见类 Javadoc）
     */
    public RealSyncEngine(AgentServerClient client, Clock clock) {
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * 对工作区执行一次完整同步（docs/01 §5）。
     *
     * <p>步骤、UP_TO_DATE 与 dryRun 语义、异常映射见类 Javadoc；本方法不抛
     * {@link AgentServerException} 以外的异常——其余失败一律转为 ERROR 报告。
     *
     * @param workspaceDir 本地工作区根目录（含 specferry.yaml 与 .specferry/local/）
     * @param options      执行选项（dryRun 只做 plan 与合并预览，不提交、不改动本地文件与 Git）
     */
    @Override
    public SyncReport sync(Path workspaceDir, EngineOptions options) {
        try {
            return doSync(workspaceDir, options);
        } catch (AgentServerException e) {
            // CLI（AgentCommands.sync）对 AgentServerException 按类别映射退出码
            // （AUTH/NETWORK → 3、PROTOCOL → 1）；引擎吞成 ERROR 报告会把它降级为退出码 1，
            // 故原样上抛保持 CLI 行为不变（见类 Javadoc「异常映射」）
            throw e;
        } catch (IOException | RuntimeException e) {
            return new SyncReport(Outcome.ERROR, REV_UNKNOWN, NOT_APPLIED, null,
                    List.of(MESSAGE_SYNC_FAILED_PREFIX + e.getMessage()), List.of());
        }
    }

    // ------------------------------------------------------------------
    // 主流程
    // ------------------------------------------------------------------

    /** docs/01 §5 的完整执行序列；各失败出口见类 Javadoc 的分步说明。 */
    private SyncReport doSync(Path workspaceDir, EngineOptions options) throws IOException {
        Objects.requireNonNull(workspaceDir, "workspaceDir must not be null");
        Objects.requireNonNull(options, "options must not be null");

        // 1. 绑定游标（docs/01 §3「.specferry/local/workspace.json」）
        IrFileStore store = new IrFileStore(workspaceDir);
        Optional<WorkspaceMeta> meta = store.readWorkspaceMeta();
        if (meta.isEmpty()) {
            return errorReport(REV_UNKNOWN, null, MESSAGE_NOT_BOUND);
        }
        WorkspaceMeta workspace = meta.get();

        // 2. Git 前置：HEAD 必须存在；非 dryRun 要求干净工作树（docs/01 §5.2）
        GitCli git = new GitCli(workspaceDir);
        String head;
        try {
            head = git.head().orElse(null);
        } catch (GitCommandException e) {
            // 非仓库目录等环境级失败：与「尚无提交」统一指回 bind（消息含 git 摘要便于定位）
            return errorReport(REV_UNKNOWN, null, MESSAGE_NEED_REPO_AND_COMMIT + "（" + e.getMessage() + "）");
        }
        if (head == null) {
            return errorReport(REV_UNKNOWN, head, MESSAGE_NEED_REPO_AND_COMMIT);
        }
        if (!options.dryRun() && !git.isClean()) {
            return errorReport(REV_UNKNOWN, head, MESSAGE_DIRTY_TREE);
        }

        // 3. plan：冻结远端水位 R 与 B→R 差量（docs/01 §5.2）
        SyncPlan plan = client.plan(workspace.projectId(), workspace.lineId());
        long remoteRev = plan.remoteRev();

        // 4. 基线映射：baseRev 不符即服务端可能从备份恢复（docs/01 §5 表格），阻断并要求重新 bind
        Optional<BaselineSnapshot> baseline = new LocalBaselineStore(store.localDir()).load();
        Map<ObjectId, ObjectNode> base;
        if (baseline.isEmpty()) {
            // 首绑定期：plan 的 changes 即全量导出（docs/01 §5.1）
            base = Map.of();
        } else if (baseline.get().baseRev() != plan.baseRev()) {
            return errorReport(remoteRev, head, MESSAGE_BASELINE_DRIFT);
        } else {
            base = baseline.get().payloads();
        }

        // 5. 本地/远端映射：远端 = 基线深拷贝 ⊕ plan.changes（墓碑即删除，docs/01 §5.2）
        Map<ObjectId, ObjectNode> local = scanFlat(store);
        Map<ObjectId, ObjectNode> remote = new LinkedHashMap<>(base.size());
        base.forEach((objectId, payload) -> remote.put(objectId, payload.deepCopy()));
        for (SyncObjectChange change : plan.changes()) {
            if (change.deleted()) {
                remote.remove(change.objectId());
            } else {
                remote.put(change.objectId(), change.payload().deepCopy());
            }
        }

        // 6. 三方合并（docs/01 §6）：冲突即阻断，不 apply、不动本地
        MergeResult mergeResult = ThreeWayMerge.mergeObjects(base, local, remote);
        if (!mergeResult.conflicts().isEmpty()) {
            return conflictReport(remoteRev, head, mergeResult, base, local, remote);
        }
        Map<ObjectId, ObjectNode> merged = mergeResult.merged();

        // 7. 组 ops 与期望根摘要（删除缺席表达，docs/01 §4「删除写墓碑」由服务端落实）
        Set<ObjectId> removedIds = collectRemoved(local.keySet(), remote.keySet(), merged.keySet());
        List<ChangeOp> ops = buildOps(removedIds, merged);
        Sha256Digest expectedRoot = rootDigest(merged);

        // 8. UP_TO_DATE 判定与 dryRun 预览（不 apply / 不 ff / 不 ack）
        if (FlatObjects.canonEquals(merged, remote) && FlatObjects.canonEquals(merged, local)) {
            return new SyncReport(Outcome.UP_TO_DATE, remoteRev, NOT_APPLIED, head,
                    List.of(MESSAGE_UP_TO_DATE_PREFIX + remoteRev + MESSAGE_UP_TO_DATE_SUFFIX), List.of());
        }
        if (options.dryRun()) {
            return new SyncReport(Outcome.UPDATED, remoteRev, NOT_APPLIED, head,
                    List.of(MESSAGE_PREVIEW_PREFIX + describeOps(ops)), List.of());
        }

        // 9. 候选提交 C：隔离 worktree（docs/01 §5.3），异常也要移除 worktree
        String candidate = buildCandidateCommit(git, head, workspace, merged, removedIds,
                plan.baseRev(), remoteRev);

        // 10. apply（runId 幂等键，docs/01 §5.4）：核对服务端独立计算的根摘要
        UUID runId = UUID.randomUUID();
        ChangeResult result = client.apply(workspace.projectId(), workspace.lineId(), runId,
                plan.baseRev(), remoteRev, plan.planToken(), plan.generation(), head,
                ops, List.of());
        if (!expectedRoot.equals(result.rootHash())) {
            return errorReport(remoteRev, head, MESSAGE_ROOT_MISMATCH);
        }

        // 11. 本地生效：复核干净与 H 后 ff-only（docs/01 §5.5；replay 同样走 ff）
        if (!git.isClean() || !head.equals(git.head().orElse(null))) {
            return errorReport(remoteRev, head, MESSAGE_RECHECK_FAILED);
        }
        try {
            git.mergeFfOnly(candidate);
        } catch (GitCommandException e) {
            return errorReport(remoteRev, head, MESSAGE_FF_FAILED_PREFIX + e.getMessage());
        }
        // ff 后恢复本机绑定游标：候选提交不跟踪 .specferry/（docs/01 §3），文件由工作区自持
        store.writeWorkspaceMeta(workspace);

        // 12. ack 推进基线并落盘快照（docs/01 §5.5「POST /api/v1/sync/ack 幂等确认基线」）
        SyncBinding after = client.ack(runId, candidate, result.rev(), result.rootHash());
        new LocalBaselineStore(store.localDir())
                .save(new BaselineSnapshot(after.generation(), after.baseRev(), merged));

        String appliedMessage = MESSAGE_APPLIED_PREFIX + plan.baseRev()
                + MESSAGE_APPLIED_REMOTE + remoteRev
                + MESSAGE_APPLIED_REV + result.rev()
                + (result.replay() ? MESSAGE_REPLAY_SUFFIX : "")
                + MESSAGE_APPLIED_OPS_SEPARATOR + describeOps(ops);
        String ffMessage = MESSAGE_FF_DONE_PREFIX + candidate
                + MESSAGE_ROOT_PREFIX
                + result.rootHash().toHex().substring(0, DIGEST_PREFIX_CHARS) + DIGEST_ELLIPSIS;
        return new SyncReport(Outcome.UPDATED, remoteRev, result.rev(), candidate,
                List.of(appliedMessage, ffMessage), List.of());
    }

    // ------------------------------------------------------------------
    // 报告构建
    // ------------------------------------------------------------------

    /** ERROR 报告：原因入 messages 首条，未提交恒为哨兵值。 */
    private static SyncReport errorReport(long remoteRev, String localHead, String message) {
        return new SyncReport(Outcome.ERROR, remoteRev, NOT_APPLIED, localHead,
                List.of(message), List.of());
    }

    /** CONFLICTS 报告：合并冲突逐条转 ConflictReport，hint 携带三侧摘要短形式。 */
    private static SyncReport conflictReport(long remoteRev, String head, MergeResult mergeResult,
            Map<ObjectId, ObjectNode> base, Map<ObjectId, ObjectNode> local,
            Map<ObjectId, ObjectNode> remote) {
        List<ConflictReport> conflicts = new ArrayList<>(mergeResult.conflicts().size());
        for (MergeConflict conflict : mergeResult.conflicts()) {
            conflicts.add(toConflictReport(conflict, base, local, remote));
        }
        String message = MESSAGE_CONFLICTS_PREFIX + conflicts.size() + MESSAGE_CONFLICTS_SUFFIX;
        return new SyncReport(Outcome.CONFLICTS, remoteRev, NOT_APPLIED, head,
                List.of(message), conflicts);
    }

    /**
     * 单处冲突 → 面向人的报告：pointer 为 null（对象级冲突）按空串归一
     * （{@link ConflictReport} 的约定），hint 含基线/本地/远端摘要短形式与处理指引。
     */
    private static ConflictReport toConflictReport(MergeConflict conflict,
            Map<ObjectId, ObjectNode> base, Map<ObjectId, ObjectNode> local,
            Map<ObjectId, ObjectNode> remote) {
        String hint = MESSAGE_CONFLICT_HINT_PREFIX + shortDigest(payloadOf(base, conflict.objectId()))
                + MESSAGE_CONFLICT_HINT_LOCAL + shortDigest(payloadOf(local, conflict.objectId()))
                + MESSAGE_CONFLICT_HINT_REMOTE + shortDigest(payloadOf(remote, conflict.objectId()))
                + MESSAGE_CONFLICT_HINT_SUFFIX;
        return new ConflictReport(conflict.objectId(),
                conflict.pointer() == null ? "" : conflict.pointer(), hint);
    }

    /** 按对象 ID 取某侧的扁平 payload；ID 非法（不应发生）或该侧缺席返回 null。 */
    private static ObjectNode payloadOf(Map<ObjectId, ObjectNode> payloads, String objectId) {
        try {
            return payloads.get(new ObjectId(objectId));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 摘要短形式：扁平 payload 规范化后取 SHA-256 的前 {@value #DIGEST_PREFIX_CHARS} 位。 */
    private static String shortDigest(ObjectNode flat) {
        if (flat == null) {
            return ABSENT_LABEL;
        }
        return Sha256Digest.of(CanonicalJson.canonicalize(flat))
                .toHex().substring(0, DIGEST_PREFIX_CHARS);
    }

    // ------------------------------------------------------------------
    // ops 与摘要
    // ------------------------------------------------------------------

    /** removed =（local ∪ remote）− merged：删除以缺席表达（docs/01 §6「删除对未变写墓碑」）。 */
    private static Set<ObjectId> collectRemoved(Set<ObjectId> localIds, Set<ObjectId> remoteIds,
            Set<ObjectId> mergedIds) {
        Set<ObjectId> removed = new TreeSet<>(Comparator.comparing(ObjectId::value));
        removed.addAll(localIds);
        removed.addAll(remoteIds);
        mergedIds.forEach(removed::remove);
        return removed;
    }

    /**
     * 组 ops：删除在前（按 ID 序），随后按 merged 迭代序逐对象 Upsert
     * （{@code ifDigest=null}，并发前置条件由服务端 runId/planToken 机制保障，docs/01 §5.4）。
     */
    private static List<ChangeOp> buildOps(Set<ObjectId> removedIds, Map<ObjectId, ObjectNode> merged) {
        List<ChangeOp> ops = new ArrayList<>(removedIds.size() + merged.size());
        for (ObjectId objectId : removedIds) {
            ops.add(new ChangeOp.Delete(objectId, null));
        }
        for (Map.Entry<ObjectId, ObjectNode> entry : merged.entrySet()) {
            ops.add(new ChangeOp.Upsert(IrObjectMapper.fromFlat(entry.getValue()), null));
        }
        return ops;
    }

    /** 期望根摘要：merged 每个对象取全量摘要后按 ID 排序计算；merged 为空取空线根摘要。 */
    private static Sha256Digest rootDigest(Map<ObjectId, ObjectNode> merged) {
        if (merged.isEmpty()) {
            return ObjectDigest.emptyRoot();
        }
        Map<ObjectId, Sha256Digest> digests = new LinkedHashMap<>(merged.size());
        for (Map.Entry<ObjectId, ObjectNode> entry : merged.entrySet()) {
            digests.put(entry.getKey(), ObjectDigest.full(IrObjectMapper.fromFlat(entry.getValue())));
        }
        return ObjectDigest.root(digests);
    }

    /** ops 计数摘要（面向人）：「将提交 N 个变更操作（upsert X、delete Y）」。 */
    private static String describeOps(List<ChangeOp> ops) {
        long upserts = ops.stream().filter(ChangeOp.Upsert.class::isInstance).count();
        // ChangeOp 只有 Upsert 与 Delete 两种形态（sealed interface）
        long deletes = ops.size() - upserts;
        return "将提交 " + ops.size() + " 个变更操作（upsert " + upserts + "、delete " + deletes + "）";
    }

    // ------------------------------------------------------------------
    // 候选提交（docs/01 §5.3 隔离 worktree）
    // ------------------------------------------------------------------

    /**
     * 在临时隔离 worktree 基于 H 构建候选提交 C。
     *
     * <p>materialize merged、remove removed、重写 specferry.yaml 后，工作树有差异才提交
     * （merged 与 H 的树内容一致时 C=H，例如只有 asset/settings 等不落地对象的场景）；
     * 无论成功失败都在 finally 移除 worktree，移除失败按尽力清理处理、不掩盖原始异常。
     *
     * @param git       主仓 GitCli（worktree 归主仓管理）
     * @param head      检出基点 H
     * @param workspace 工作区元数据（候选提交只带 projectId 元数据，不带本机绑定游标）
     * @param merged    合并后的扁平对象集合
     * @param removedIds 待删除对象 ID
     * @param baseRev   基线 revision B（提交信息用）
     * @param remoteRev 远端水位 R（提交信息用）
     * @return 候选提交的完整对象名 C
     * @throws IOException 临时目录创建、对象落盘或扫描删除失败
     */
    private String buildCandidateCommit(GitCli git, String head, WorkspaceMeta workspace,
            Map<ObjectId, ObjectNode> merged, Set<ObjectId> removedIds,
            long baseRev, long remoteRev) throws IOException {
        Path worktree = Files.createTempDirectory(TEMP_WORKTREE_PREFIX);
        boolean added = false;
        try {
            git.worktreeAdd(worktree, head);
            added = true;
            IrFileStore worktreeStore = new IrFileStore(worktree);
            GitCli worktreeGit = new GitCli(worktree);
            // docs/01 §3「.specferry/local/ 全部忽略」：先清空既有对象文件再重写合并结果——
            // 对象可能被重排路径（本地手工放置的位置与 kind 布局不符时），残留会造成重复 ID；
            // 本机绑定游标解除跟踪并写 .gitignore，文件保留在磁盘、不再进入提交
            for (ObjectId previousId : worktreeStore.scan().keySet()) {
                worktreeStore.remove(previousId);
            }
            List<IrObject> objects = new ArrayList<>(merged.size());
            for (ObjectNode flat : merged.values()) {
                objects.add(IrObjectMapper.fromFlat(flat));
            }
            worktreeStore.materialize(objects);
            for (ObjectId objectId : removedIds) {
                worktreeStore.remove(objectId);
            }
            worktreeStore.writeWorkspaceMeta(new WorkspaceMeta(workspace.projectId(), null, null, null));
            Files.writeString(worktree.resolve(LOCAL_GITIGNORE_NAME), LOCAL_GITIGNORE_CONTENT);
            worktreeGit.untrackPath(LOCAL_META_PATH);

            if (!worktreeGit.isClean()) {
                worktreeGit.commitAll(COMMIT_MESSAGE_PREFIX + baseRev + COMMIT_MESSAGE_ARROW + remoteRev);
            }
            return worktreeGit.revParse("HEAD");
        } finally {
            if (added) {
                try {
                    git.worktreeRemove(worktree);
                } catch (RuntimeException e) {
                    // 尽力清理：移除失败不掩盖候选提交阶段的原始异常；
                    // 残留的临时目录与 worktree 注册由后续 sync 或操作系统回收
                }
            }
        }
    }

    /** 本地映射：扫描工作区并把每个对象重建为扁平形态（docs/01 §2，与文件/API 同构）。 */
    private static Map<ObjectId, ObjectNode> scanFlat(IrFileStore store) throws IOException {
        Map<ObjectId, IrObject> scanned = store.scan();
        Map<ObjectId, ObjectNode> local = new LinkedHashMap<>(scanned.size());
        for (IrObject object : scanned.values()) {
            local.put(object.id(), FlatObjects.toFlat(object));
        }
        return local;
    }
}
