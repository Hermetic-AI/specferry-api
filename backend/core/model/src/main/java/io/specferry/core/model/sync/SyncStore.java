package io.specferry.core.model.sync;

import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.ChangeOp;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Git 双向同步的存储端口（docs/01 §5「同步协议与恢复」）。
 *
 * <p>实现方保证 {@link #plan}、{@link #applySync} 与 {@link #ack} 各自在单个数据库事务内完成
 * 绑定行的锁定、防漂移校验与基线推进；{@link #applySync} 内部以 {@code REQUIRED} 传播调用
 * {@code RevisionStore.apply}，与版本写入同事务提交或回滚。事务不延伸到 Git 等外部操作。
 *
 * <p>生命周期：绑定可被 {@link #disableBinding} 禁用（plan/apply/ack 拒绝）；待确认的 run 可被
 * {@link #abandonRun} 放弃进入 {@link SyncRunState#ABANDONED}，阻止后续 ACK。
 */
public interface SyncStore {

    /**
     * 建立 Git 仓库与协作线的绑定（不记录创建者）。幂等：同一唯一键（项目、线、实例、ref、子目录）
     * 已存在即返回现有绑定；新绑定以 {@code baseRev=0}、空根摘要与代次 0 起步。
     */
    default SyncBinding initBinding(ObjectId projectId, ObjectId lineId, String ref, String subdir) {
        return initBinding(projectId, lineId, ref, subdir, null);
    }

    /**
     * 建立绑定并记录创建者。幂等：同一唯一键已存在即返回现有绑定（不重复插入）。
     *
     * @param createdBy 创建者用户 ID，可为 null（兼容旧调用）
     */
    SyncBinding initBinding(ObjectId projectId, ObjectId lineId, String ref, String subdir, ObjectId createdBy);

    /** 仅返回唯一启用的绑定。 */
    Optional<SyncBinding> findBinding(ObjectId projectId, ObjectId lineId);

    /** 按绑定内部标识查找绑定。 */
    Optional<SyncBinding> findBindingById(ObjectId bindingId);

    /**
     * 列出项目下的绑定（含已禁用）。{@code lineId} 为 null 时返回项目全部绑定，否则仅该线。
     */
    List<SyncBinding> listBindings(ObjectId projectId, ObjectId lineId);

    /**
     * 禁用（解绑）绑定；幂等，已禁用时直接返回当前绑定。
     *
     * @throws IllegalStateException 绑定不存在
     */
    SyncBinding disableBinding(ObjectId bindingId);

    /**
     * 更新绑定的 Git 引用与仓库内子目录（PATCH 绑定）。目标改变时要求无待确认运行，重置基线并递增代次。
     *
     * @param bindingId 绑定内部标识
     * @param ref       新 Git 引用（非空；调用方负责合并「省略则保持原值」的语义）
     * @param subdir    新子目录，null 归一为空串（整个仓库）
     * @return 更新后的绑定
     * @throws IllegalStateException 绑定不存在
     * @throws SyncConflictException 绑定已禁用，或同一唯一键（项目/线/实例/ref/subdir）已存在其他绑定
     */
    default SyncBinding updateBinding(ObjectId bindingId, String ref, String subdir) {
        throw new UnsupportedOperationException("updateBinding 未实现");
    }

    /**
     * 生成同步计划：冻结远端水位 R，返回绑定基线 B→R 的差量（含墓碑）；B=0 时为活动对象的全量
     * 导出。不改水位、不产生版本。已禁用绑定按基线过期拒绝。
     *
     * @throws IllegalStateException 绑定不存在
     * @throws SyncConflictException 绑定已禁用或基线超出当前水位
     */
    default SyncPlan plan(ObjectId projectId, ObjectId lineId) {
        return plan(projectId, lineId, null);
    }

    SyncPlan plan(ObjectId projectId, ObjectId lineId, ObjectId bindingId);

    /**
     * 应用一次同步（旧签名，兼容调用方）：以项目 owner 作为提交主体。新路径应使用带
     * {@code actorId} 的重载以记录真实操作者。
     */
    default SyncResult applySync(ObjectId projectId, ObjectId lineId, UUID runId, long baseRev, long expectedRev,
            String planToken, long generation, String localHead,
            List<ChangeOp> ops, List<SyncConflictRecord> conflicts) {
        return applySync(projectId, lineId, null, runId, baseRev, expectedRev, planToken, generation,
                localHead, ops, conflicts);
    }

    /**
     * 应用一次同步：单事务内锁定绑定行 → 幂等回查 run（同 runId 同输入
     * 才重放，同 runId 异输入拒绝）→「每绑定至多一个待确认 run」→ 调 {@code RevisionStore.apply}
     * （同事务）→ 写 run（含完整输入摘要与操作者）与冲突记录。
     *
     * @param projectId   项目
     * @param lineId      协作线
     * @param actorId     实际操作者用户 ID（新路径必传；旧调用为 null 时回退项目 owner）
     * @param runId       run 身份，同时作为变更提交的幂等键
     * @param baseRev     计划所依据的绑定基线 revision
     * @param expectedRev 客户端计划冻结的远端水位 R，与存储当前水位做 CAS
     * @param planToken   plan 返回的防漂移令牌
     * @param generation  客户端持有的绑定代次
     * @param localHead   客户端所在本地 Git 提交，可为空串
     * @param ops         合并结果的变更操作
     * @param conflicts   冲突处置记录，可为空列表
     * @throws SyncConflictException 代次、令牌或基线过期；绑定已禁用；同 runId 异输入；同绑定存在其他待确认 run；run 已放弃
     * @throws IllegalStateException 绑定不存在
     */
    default SyncResult applySync(ObjectId projectId, ObjectId lineId, ObjectId actorId, UUID runId, long baseRev,
            long expectedRev, String planToken, long generation, String localHead,
            List<ChangeOp> ops, List<SyncConflictRecord> conflicts) {
        return applySync(projectId, lineId, actorId, runId, baseRev, expectedRev, planToken, generation,
                localHead, ops, conflicts, null, () -> {});
    }

    /** 在绑定锁内核实完整输入，只有新提交才执行现状校验。 */
    SyncResult applySync(ObjectId projectId, ObjectId lineId, ObjectId actorId, UUID runId, long baseRev,
            long expectedRev, String planToken, long generation, String localHead, List<ChangeOp> ops,
            List<SyncConflictRecord> conflicts, ObjectId bindingId, Runnable validateNewRun);

    /** 按 runId 查询 run 视图；不存在返回空。 */
    Optional<SyncRunView> findRun(UUID runId);

    /**
     * 放弃一个待确认 run：PLANNED/DB_APPLIED → ABANDONED，保留 result/actor 等审计字段，并阻止后续 ACK。
     * 已 ABANDONED 幂等返回当前视图。
     *
     * @throws SyncConflictException run 不存在，或状态不是待确认（ACKED/FAILED 不可放弃）
     */
    SyncRunView abandonRun(UUID runId, ObjectId actorId);

    /**
     * 确认一次 run：校验 {@code (rev, rootHash)} 与提交结果一致后推进绑定基线并递增代次。
     * 幂等：已 ACK 的 run 再次确认返回当前绑定。
     *
     * @param runId      已提交（DB_APPLIED）的 run
     * @param resultHead 客户端本地生效的 Git 提交
     * @param rev        待确认的结果 revision
     * @param rootHash   待确认的结果根摘要
     * @throws SyncConflictException run 不存在（如服务从旧备份恢复）、绑定已禁用或 run 已放弃
     * @throws IllegalStateException run 尚未提交，或确认参数与提交结果不一致
     */
    default SyncBinding ack(UUID runId, String resultHead, long rev, Sha256Digest rootHash) {
        return ack(runId, resultHead, rev, rootHash, null, null, null);
    }

    SyncBinding ack(UUID runId, String resultHead, long rev, Sha256Digest rootHash,
            ObjectId projectId, ObjectId lineId, ObjectId bindingId);
}
