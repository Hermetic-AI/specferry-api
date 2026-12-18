package io.specferry.core.model.sync;

import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;

import java.util.Objects;

/**
 * Git 仓库与协作线的同步绑定（docs/01 §5「首次绑定」）。
 *
 * <p>绑定保存上次经 {@code ack} 确认的基线：空绑定以 {@code baseRev=0}、空根摘要起步；每次
 * ACK 后基线推进到确认的 {@code (rev, root)} 且 {@code generation} 递增。基线与代次共同构成
 * 「防漂移」凭据——携带过期代次或基线的请求一律按基线过期拒绝。{@code disabled=true} 表示绑定
 * 已被解绑/禁用，plan/apply/ack 一律拒绝。
 *
 * @param id         绑定内部标识（BINARY(16) 对应的 ObjectId），旧 8 参构造可为 null
 * @param projectId  项目
 * @param lineId     协作线
 * @param ref        Git 引用（如 {@code refs/heads/main}）
 * @param subdir     仓库内子目录，空串表示整个仓库
 * @param baseRev    已确认基线 revision；从未同步过为 0
 * @param baseHead   基线对应的 Git 提交，未确认过任何提交为 null
 * @param baseRoot   基线 revision 的根摘要；{@code baseRev=0} 时空线根摘要
 * @param generation 绑定代次，每次 ACK 递增；请求携带不一致的代次即基线过期
 * @param disabled   是否已禁用/解绑
 */
public record SyncBinding(
        ObjectId id,
        ObjectId projectId,
        ObjectId lineId,
        String ref,
        String subdir,
        long baseRev,
        String baseHead,
        Sha256Digest baseRoot,
        long generation,
        boolean disabled) {

    public SyncBinding {
        Objects.requireNonNull(projectId, "projectId must not be null");
        Objects.requireNonNull(lineId, "lineId must not be null");
        Objects.requireNonNull(ref, "ref must not be null");
        if (ref.isBlank()) {
            throw new IllegalArgumentException("ref 不能为空");
        }
        subdir = subdir == null ? "" : subdir;
        if (baseRev < 0) {
            throw new IllegalArgumentException("baseRev 不能为负数: " + baseRev);
        }
        if (generation < 0) {
            throw new IllegalArgumentException("generation 不能为负数: " + generation);
        }
        Objects.requireNonNull(baseRoot, "baseRoot must not be null");
    }

    /** 兼容旧 8 参构造：无内部标识、未禁用。 */
    public SyncBinding(ObjectId projectId, ObjectId lineId, String ref, String subdir,
            long baseRev, String baseHead, Sha256Digest baseRoot, long generation) {
        this(null, projectId, lineId, ref, subdir, baseRev, baseHead, baseRoot, generation, false);
    }

    /** 兼容 9 参构造：带内部标识、未禁用。 */
    public SyncBinding(ObjectId id, ObjectId projectId, ObjectId lineId, String ref, String subdir,
            long baseRev, String baseHead, Sha256Digest baseRoot, long generation) {
        this(id, projectId, lineId, ref, subdir, baseRev, baseHead, baseRoot, generation, false);
    }
}
