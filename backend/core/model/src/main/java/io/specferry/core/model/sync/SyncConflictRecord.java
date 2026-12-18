package io.specferry.core.model.sync;

import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;

import java.util.Objects;
import java.util.Set;

/**
 * 一次同步 run 中按 JSON Pointer 记录的冲突处置（docs/01 §5「合并」）。
 *
 * <p>冲突正文默认留在本机；上传侧只登记摘要三元组与处置结论，供审计与冲突复核。
 *
 * @param objectId     冲突对象
 * @param pointer      对象内的 JSON Pointer，对象级冲突为空串
 * @param baseDigest   基线侧摘要，基线缺失该指针为 null
 * @param localDigest  本地侧摘要，本地缺失该指针为 null
 * @param remoteDigest 远端侧摘要，远端缺失该指针为 null
 * @param resolution   处置结论：{@code kept_local} / {@code kept_remote} / {@code manual}
 * @param resolver     处置人标识，机器裁决为 null
 */
public record SyncConflictRecord(
        ObjectId objectId,
        String pointer,
        Sha256Digest baseDigest,
        Sha256Digest localDigest,
        Sha256Digest remoteDigest,
        String resolution,
        String resolver) {

    /** 保留本地版本。 */
    public static final String RESOLUTION_KEPT_LOCAL = "kept_local";

    /** 保留远端版本。 */
    public static final String RESOLUTION_KEPT_REMOTE = "kept_remote";

    /** 人工整合，最终内容随本次 apply 上传。 */
    public static final String RESOLUTION_MANUAL = "manual";

    private static final Set<String> RESOLUTIONS =
            Set.of(RESOLUTION_KEPT_LOCAL, RESOLUTION_KEPT_REMOTE, RESOLUTION_MANUAL);

    public SyncConflictRecord {
        Objects.requireNonNull(objectId, "objectId must not be null");
        Objects.requireNonNull(pointer, "pointer must not be null");
        Objects.requireNonNull(resolution, "resolution must not be null");
        if (!RESOLUTIONS.contains(resolution)) {
            throw new IllegalArgumentException("resolution 只接受 kept_local、kept_remote 或 manual: " + resolution);
        }
    }
}
