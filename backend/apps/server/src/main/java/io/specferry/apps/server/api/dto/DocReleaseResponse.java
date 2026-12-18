package io.specferry.apps.server.api.dto;

/**
 * 文档发布视图（docs/03 §4.2）。
 *
 * @param releaseId         发布 ID
 * @param siteId            目标站点 ID
 * @param projectId         所属项目 ID
 * @param lineId            协作线 ID
 * @param rev               构建所用的固定 revision
 * @param audience          受众快照
 * @param themeVersion      主题版本（P0 固定 p0）
 * @param manifestHash      产物清单摘要（64 位十六进制），未构建成功为 null
 * @param state             发布状态：QUEUED / BUILDING / READY / FAILED
 * @param error             构建失败摘要，无失败为 null
 * @param creator           发起发布的用户 ID
 * @param sourceRootHash    发布固定版本的来源根摘要（64 位十六进制）
 * @param publishSeq        入队时的站点发布序号
 * @param notDeployedReason 构建成功但未上线的原因，已上线或未就绪为 null
 * @param buildAttempt      当前构建尝试次数（租约回收/人工重试后可观测）
 */
public record DocReleaseResponse(
        String releaseId,
        String siteId,
        String projectId,
        String lineId,
        long rev,
        String audience,
        String themeVersion,
        String manifestHash,
        String state,
        String error,
        String creator,
        String sourceRootHash,
        long publishSeq,
        String notDeployedReason,
        int buildAttempt) {

    /** 兼容旧构造：不携带来源摘要、发布序号、未上线原因与尝试次数。 */
    public DocReleaseResponse(String releaseId, String siteId, String projectId, String lineId, long rev,
            String audience, String themeVersion, String manifestHash, String state, String error,
            String creator) {
        this(releaseId, siteId, projectId, lineId, rev, audience, themeVersion, manifestHash, state,
                error, creator, null, 0L, null, 0);
    }

    /** 兼容上一版构造：不携带尝试次数。 */
    public DocReleaseResponse(String releaseId, String siteId, String projectId, String lineId, long rev,
            String audience, String themeVersion, String manifestHash, String state, String error,
            String creator, String sourceRootHash, long publishSeq, String notDeployedReason) {
        this(releaseId, siteId, projectId, lineId, rev, audience, themeVersion, manifestHash, state,
                error, creator, sourceRootHash, publishSeq, notDeployedReason, 0);
    }
}
