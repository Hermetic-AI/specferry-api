package io.specferry.core.model.doc;

import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * 一次发布（docs/03 §4.2）：固定 (项目, 协作线, revision) 的文档构建记录。
 *
 * <p>发布入队即锁定当时的 {@code rev}；worker 按「读取 revision R」语义取对象渲染产物，成功后
 * 回填 {@code manifestHash} 并置 READY。{@code rev} 为该发布构建的固定版本，与协作线水位无关。
 *
 * <p>{@code sourceRootHash} 是入队时校验并固定的来源版本根摘要（不可变）；{@code publishSeq} 是
 * 入队时站点发布序号，用于构建完成后判断本次发布是否仍是站点当前意图；{@code workerId}、
 * {@code buildAttempt} 与 {@code leaseUntil} 用于 BUILDING 任务租约与迟到执行者隔离；
 * {@code notDeployedReason} 记录构建成功但因被更新发布或回滚取代而未上线的说明。
 *
 * @param releaseId         发布身份
 * @param siteId            目标站点
 * @param projectId         所属项目（冗余存储，避免按站点反查项目）
 * @param lineId            协作线
 * @param rev               构建所用的固定 revision
 * @param audience          受众快照，P0 只支持 MEMBERS
 * @param themeVersion      主题版本，P0 固定 {@code p0}
 * @param manifestHash      构建产物清单（manifest.json 字节）的 SHA-256，未构建成功为 null
 * @param state             发布状态（见 {@link DocReleaseState}）
 * @param error             构建失败摘要，成功或未失败为 null
 * @param creator           发起发布的用户
 * @param sourceRootHash    发布固定版本的来源根摘要（入队时校验，不可变）
 * @param publishSeq        入队时的站点发布序号
 * @param buildAttempt      当前构建尝试次数（每次认领 +1）
 * @param leaseUntil        当前构建租约截止时间（UTC），非 BUILDING 为 null
 * @param workerId          当前认领构建的 worker 标识
 * @param notDeployedReason 已就绪但未上线的原因，已上线或未就绪为 null
 */
public record DocRelease(ObjectId releaseId, ObjectId siteId, ObjectId projectId, ObjectId lineId,
        long rev, String audience, String themeVersion, Sha256Digest manifestHash,
        DocReleaseState state, String error, ObjectId creator,
        Sha256Digest sourceRootHash, long publishSeq, int buildAttempt, LocalDateTime leaseUntil,
        String workerId, String notDeployedReason, ObjectId artifactId) {

    public DocRelease(ObjectId releaseId, ObjectId siteId, ObjectId projectId, ObjectId lineId,
            long rev, String audience, String themeVersion, Sha256Digest manifestHash,
            DocReleaseState state, String error, ObjectId creator, Sha256Digest sourceRootHash,
            long publishSeq, int buildAttempt, LocalDateTime leaseUntil, String workerId, String notDeployedReason) {
        this(releaseId, siteId, projectId, lineId, rev, audience, themeVersion, manifestHash, state, error,
                creator, sourceRootHash, publishSeq, buildAttempt, leaseUntil, workerId, notDeployedReason, null);
    }

    public DocRelease {
        Objects.requireNonNull(releaseId, "releaseId must not be null");
        Objects.requireNonNull(siteId, "siteId must not be null");
        Objects.requireNonNull(projectId, "projectId must not be null");
        Objects.requireNonNull(lineId, "lineId must not be null");
        Objects.requireNonNull(audience, "audience must not be null");
        Objects.requireNonNull(themeVersion, "themeVersion must not be null");
        Objects.requireNonNull(state, "state must not be null");
        Objects.requireNonNull(creator, "creator must not be null");
        if (rev < 0) {
            throw new IllegalArgumentException("rev 不能为负数: " + rev);
        }
        if (publishSeq < 0) {
            throw new IllegalArgumentException("publishSeq 不能为负数: " + publishSeq);
        }
        if (buildAttempt < 0) {
            throw new IllegalArgumentException("buildAttempt 不能为负数: " + buildAttempt);
        }
    }

    /** 兼容旧构造：未携带来源摘要、发布序号与租约字段（用于既有测试与历史视图）。 */
    public DocRelease(ObjectId releaseId, ObjectId siteId, ObjectId projectId, ObjectId lineId,
            long rev, String audience, String themeVersion, Sha256Digest manifestHash,
            DocReleaseState state, String error, ObjectId creator) {
        this(releaseId, siteId, projectId, lineId, rev, audience, themeVersion, manifestHash,
                state, error, creator, null, 0L, 0, null, null, null);
    }
}
