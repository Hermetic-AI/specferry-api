package io.specferry.core.model.doc;

import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 文档发布存储端口（docs/03 §4.2「发布事务」）。
 *
 * <p>站点的 {@code lock_version} 是全部写路径的乐观并发闸：{@link #createRelease}、
 * {@link #finishBuild} 的当前发布切换与 {@link #rollback} 都以「CAS 匹配后 +1」推进，
 * 冲突一律抛 {@link IllegalStateException}（实现方以 {@link DocConflictException} 表达）。
 * 实现方保证多步写路径（CAS + 插入 / READY + 切站）在单个事务内完成。
 *
 * <p>站点 {@code publish_seq}/{@code target_release_id} 记录最后一次发布或回滚意图：
 * 发布入队与回滚都会推进序号并改写目标发布，构建完成只有在站点仍指向本次发布且序号一致时
 * 才切换 {@code current_release_id}；失去资格的构建保持 READY 并记录未上线原因。
 */
public interface DocStore {

    /** 将不可变目录、清单、资源和站点切换放在同一执行权校验事务。 */
    DocRelease publishBuild(ObjectId releaseId, Sha256Digest manifestHash, String workerId,
            int buildAttempt, ObjectId artifactId, List<io.specferry.core.model.revision.StoredObject> objects);

    /**
     * 创建文档站点。
     *
     * @throws IllegalStateException 项目下同名 slug 已存在（unique(project, slug) 冲突）
     */
    DocSite createSite(ObjectId projectId, String slug, String audience, ObjectId creator);

    /**
     * 带幂等回执的建站：同一 (actor, idemKey) 同请求摘要返回原站点，异摘要抛冲突。
     * 无幂等键时保持旧行为。
     */
    default DocSite createSite(ObjectId projectId, String slug, String audience, ObjectId creator,
            UUID idempotencyKey, Sha256Digest inputHash) {
        return createSite(projectId, slug, audience, creator);
    }

    /** 按站点 ID 查询。 */
    Optional<DocSite> findSite(ObjectId siteId);

    /** 项目的全部站点，创建时间升序。 */
    List<DocSite> listSites(ObjectId projectId);

    /**
     * 创建一次发布：CAS 站点 {@code lock_version} 匹配才插入 QUEUED 行并 +1。
     *
     * @param expectedSiteVersion 调用方持有的站点版本（CAS 基准）
     * @throws IllegalStateException lock_version 不匹配（并发修改，须刷新后重试）
     */
    DocRelease createRelease(ObjectId siteId, ObjectId projectId, ObjectId lineId, long rev,
            String audience, ObjectId creator, long expectedSiteVersion);

    /**
     * 带来源根摘要与幂等回执的创建发布：CAS 站点 lock_version 后同时推进
     * {@code publish_seq}、设置 {@code target_release_id} 为新发布，并记录来源 root 与发布序号。
     * 无幂等键时不做回执；旧签名默认委托到旧方法。
     */
    default DocRelease createRelease(ObjectId siteId, ObjectId projectId, ObjectId lineId, long rev,
            String audience, ObjectId creator, long expectedSiteVersion,
            Sha256Digest sourceRootHash, UUID idempotencyKey, Sha256Digest inputHash) {
        return createRelease(siteId, projectId, lineId, rev, audience, creator, expectedSiteVersion);
    }

    /** 按发布 ID 查询。 */
    Optional<DocRelease> findRelease(ObjectId releaseId);

    /** 站点的全部发布，创建时间升序。 */
    List<DocRelease> listReleases(ObjectId siteId);

    /**
     * worker 认领下一条待构建发布：单事务内先回收租约过期的 BUILDING（未超上限置回 QUEUED，
     * 超上限置 FAILED），再以 {@code FOR UPDATE SKIP LOCKED} 取一条 QUEUED 并置 BUILDING，
     * 写入 workerId、build_attempt+1 与租约截止时间。同一站点已有 BUILDING 时跳过该站点，
     * 保证同站点保序、跨站点并行。多 worker 并行调用安全。
     */
    Optional<DocRelease> claimNext(String workerId, long leaseSeconds);

    /**
     * 带最大尝试次数的认领：租约过期且尝试次数达到上限的发布直接置 FAILED，避免无限重试。
     */
    default Optional<DocRelease> claimNext(String workerId, long leaseSeconds, int maxAttempts) {
        return claimNext(workerId, leaseSeconds);
    }

    /**
     * 旧认领入口：委托 {@link #claimNext(String, long)}，生成临时 worker 标识并使用默认租约。
     */
    default Optional<DocRelease> claimNextQueued() {
        return claimNext("legacy-worker-" + UUID.randomUUID(), 60L);
    }

    /**
     * 旧回填入口：按发布当前记录的 worker/attempt 委托到带执行者校验的回填。
     */
    default DocRelease finishBuild(ObjectId releaseId, Sha256Digest manifestHash, boolean success, String error) {
        DocRelease current = findRelease(releaseId).orElseThrow(
                () -> new DocConflictException("发布不存在，无法回填构建结果: " + releaseId.value()));
        return finishBuild(releaseId, manifestHash, success, error, current.workerId(), current.buildAttempt());
    }

    /**
     * 回填构建结果（带执行者与尝试次数校验）。
     *
     * <p>SQL 条件必须同时匹配 {@code release_id + state='BUILDING' + worker_id + build_attempt}；
     * 不匹配（重复回填、租约被回收后旧 worker 迟到、新 worker 已接管）抛
     * {@link DocConflictException}，不得覆盖当前状态。
     *
     * <p>成功：置 READY、落 manifestHash、清空 not_deployed_reason；仅当站点
     * {@code target_release_id = releaseId AND publish_seq = release.publish_seq} 时才切换
     * {@code current_release_id} 并 {@code lock_version + 1}；否则保持 READY 并写入
     * {@code not_deployed_reason}，不修改站点。失败：置 FAILED 并保留 error 摘要，站点不变。
     */
    DocRelease finishBuild(ObjectId releaseId, Sha256Digest manifestHash, boolean success, String error,
            String workerId, int buildAttempt);

    /**
     * 回滚站点到历史发布：只允许切到 READY 状态的发布，CAS 匹配 {@code lock_version} 后
     * 切换 {@code current_release_id}、推进 {@code publish_seq} 并将 {@code target_release_id}
     * 指向目标发布，从而令在途旧构建失去上线资格。
     *
     * @throws IllegalStateException 发布不存在/不属于该站点/非 READY，或 lock_version 不匹配
     */
    DocSite rollback(ObjectId siteId, ObjectId releaseId, long expectedSiteVersion);

    /**
     * 人工重试失败发布（P0-05 运维入口）：只允许 FAILED 发布；CAS 匹配站点 lock_version 后
     * 推进 publish_seq、将站点意图指向该发布，并把发布重置为 QUEUED（清零 build_attempt）。
     *
     * @throws IllegalStateException 发布不存在/不属于该站点/非 FAILED，或 lock_version 不匹配
     */
    default DocRelease retryRelease(ObjectId siteId, ObjectId releaseId, long expectedSiteVersion) {
        throw new UnsupportedOperationException("retryRelease 未实现");
    }

    /**
     * 人工取消排队/构建中的发布：CAS 匹配站点 lock_version 后推进 publish_seq、把目标意图
     * 恢复为当前发布（令在途旧构建失去上线资格），并将发布置为 FAILED。
     *
     * @throws IllegalStateException 发布不存在/不属于该站点/状态不允许取消，或 lock_version 不匹配
     */
    default DocRelease cancelRelease(ObjectId siteId, ObjectId releaseId, long expectedSiteVersion) {
        throw new UnsupportedOperationException("cancelRelease 未实现");
    }
}
