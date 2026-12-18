package io.specferry.apps.server.api.dto;

/**
 * 变更提交响应（docs/01 §4）。
 *
 * @param rev             生效（或幂等重放）的提交 revision
 * @param rootHash        提交 revision 的根摘要（64 位十六进制；重放时为原提交根摘要）
 * @param replay          是否为幂等重放：true 表示本次没有产生新版本
 * @param currentRev      响应时协作线当前水位（可能大于提交 revision）
 * @param currentRootHash 响应时协作线当前根摘要（64 位十六进制）
 */
public record ChangeResponse(
        long rev,
        String rootHash,
        boolean replay,
        long currentRev,
        String currentRootHash,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String bindingId) {

    public ChangeResponse(long rev, String rootHash, boolean replay, long currentRev, String currentRootHash) {
        this(rev, rootHash, replay, currentRev, currentRootHash, null);
    }

    /** 兼容旧调用：当前版本字段默认与提交版本一致。 */
    public ChangeResponse(long rev, String rootHash, boolean replay) {
        this(rev, rootHash, replay, rev, rootHash);
    }
}
