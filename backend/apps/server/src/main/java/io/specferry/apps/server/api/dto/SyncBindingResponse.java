package io.specferry.apps.server.api.dto;

/**
 * 同步绑定响应（docs/01 §5）。
 *
 * @param projectId  项目 ID
 * @param lineId     协作线 ID
 * @param ref        Git 引用
 * @param subdir     仓库内子目录，空串表示整个仓库
 * @param baseRev    已确认基线 revision；从未同步过为 0
 * @param baseHead   基线对应的 Git 提交，未确认过任何提交为 null
 * @param baseRoot   基线根摘要（64 位十六进制）
 * @param generation 绑定代次，每次 ACK 递增
 * @param bindingId  绑定内部标识（用于禁用/解绑端点）
 * @param disabled   是否已禁用/解绑
 */
public record SyncBindingResponse(
        String projectId,
        String lineId,
        String ref,
        String subdir,
        long baseRev,
        String baseHead,
        String baseRoot,
        long generation,
        String bindingId,
        boolean disabled) {

    /** 兼容旧 8 参构造：不携带绑定标识、未禁用。 */
    public SyncBindingResponse(String projectId, String lineId, String ref, String subdir,
            long baseRev, String baseHead, String baseRoot, long generation) {
        this(projectId, lineId, ref, subdir, baseRev, baseHead, baseRoot, generation, null, false);
    }
}
