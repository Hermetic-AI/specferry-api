package io.specferry.core.model.doc;

import io.specferry.core.model.ObjectId;

import java.util.Objects;

/**
 * 文档站点（docs/03 §4.2）：一个项目面向一种受众的固定文档入口。
 *
 * <p>{@code lock_version} 是站点级乐观并发版本（P0 从 0 起）：建发布、切换当前发布与回滚都以
 * 「CAS 匹配 lock_version 后 +1」完成，并发冲突抛 {@link DocConflictException}。
 * {@code publishSeq} 是站点发布意图序号，每次建发布或回滚都会 +1；{@code targetReleaseId} 记录
 * 最后一次有效操作期望上线的发布。构建完成只有在二者仍与发布记录一致时才允许切换当前发布。
 *
 * @param siteId           站点身份
 * @param projectId        所属项目
 * @param slug             站点标识，项目内唯一（unique(project, slug)）
 * @param audience         受众，P0 只支持 MEMBERS（成员站）
 * @param currentReleaseId 当前生效的发布，从未成功发布过为 null
 * @param lockVersion      乐观并发版本号，每次 CAS 成功后加一
 * @param publishSeq       发布意图序号，每次建发布或回滚加一
 * @param targetReleaseId  最后一次发布/回滚期望上线的发布 ID，无意图为 null
 */
public record DocSite(ObjectId siteId, ObjectId projectId, String slug, String audience,
        ObjectId currentReleaseId, long lockVersion, long publishSeq, ObjectId targetReleaseId) {

    public DocSite {
        Objects.requireNonNull(siteId, "siteId must not be null");
        Objects.requireNonNull(projectId, "projectId must not be null");
        Objects.requireNonNull(slug, "slug must not be null");
        Objects.requireNonNull(audience, "audience must not be null");
        if (lockVersion < 0) {
            throw new IllegalArgumentException("lockVersion 不能为负数: " + lockVersion);
        }
        if (publishSeq < 0) {
            throw new IllegalArgumentException("publishSeq 不能为负数: " + publishSeq);
        }
    }

    /** 兼容旧构造：未携带发布意图字段（用于既有测试与旧视图）。 */
    public DocSite(ObjectId siteId, ObjectId projectId, String slug, String audience,
            ObjectId currentReleaseId, long lockVersion) {
        this(siteId, projectId, slug, audience, currentReleaseId, lockVersion, 0L, null);
    }
}
