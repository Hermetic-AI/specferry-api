package io.specferry.apps.server.api.dto;

import java.util.List;

/**
 * OpenAPI 导入响应（docs/03 §3 导入流程的 HTTP 形态）。
 *
 * @param rev      生效（或幂等重放）的 revision
 * @param rootHash 提交 revision 的根摘要（64 位十六进制；重放时为原提交根摘要）
 * @param replay   是否为幂等重放：true 表示本次没有产生新版本
 * @param counts   导入统计
 * @param losses   损失报告条目（warning/blocked 原样透传，docs/03 §3）
 * @param warning  存在 blocked 级损失时的提示文本，无则为 null
 * @param noop     本次导入是否未产生新版本（幂等重放或内容与现有对象集一致）
 */
public record ImportOpenApiResponse(
        long rev,
        String rootHash,
        boolean replay,
        Counts counts,
        List<LossView> losses,
        String warning,
        boolean noop) {

    public ImportOpenApiResponse {
        losses = losses == null ? List.of() : List.copyOf(losses);
    }

    /** 兼容旧调用：noop 默认与 replay 同值。 */
    public ImportOpenApiResponse(long rev, String rootHash, boolean replay, Counts counts,
            List<LossView> losses, String warning) {
        this(rev, rootHash, replay, counts, losses, warning, replay);
    }

    /**
     * 导入统计。
     *
     * @param operations  operation 对象数量
     * @param schemas     schema 对象数量
     * @param folders     folder 对象数量
     * @param hasSettings 是否生成了单例 settings 对象
     */
    public record Counts(int operations, int schemas, int folders, boolean hasSettings) {
    }

    /**
     * 导入预览（dry-run，不写库）：基准水位、候选变更（add/update/keep）、冲突与损失报告。
     *
     * @param baseRev      当前协作线水位（空线为 0）
     * @param baseRootHash 当前根摘要（64 位十六进制）
     * @param changes      候选对象变更列表
     * @param conflicts    合并冲突或最终对象集校验失败
     * @param losses       损失报告
     * @param warning      存在 blocked 级损失时的提示文本
     * @param planToken    预览计划令牌；apply 时携带可校验基准未漂移（baseRev/baseRoot/文档/合并计划）
     */
    public record Preview(
            long baseRev,
            String baseRootHash,
            List<PreviewChange> changes,
            List<PreviewConflict> conflicts,
            List<LossView> losses,
            String warning,
            String planToken) {

        public Preview {
            changes = changes == null ? List.of() : List.copyOf(changes);
            conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
            losses = losses == null ? List.of() : List.copyOf(losses);
        }

        /** 兼容旧调用：未携带 planToken 的预览。 */
        public Preview(long baseRev, String baseRootHash, List<PreviewChange> changes,
                List<PreviewConflict> conflicts, List<LossView> losses, String warning) {
            this(baseRev, baseRootHash, changes, conflicts, losses, warning, null);
        }
    }

    /**
     * 预览中的单个候选对象变更。
     *
     * @param action   add / update / keep
     * @param objectId 目标对象 ID（匹配既有对象时为其 ID，新对象为候选 ID）
     * @param kind     对象种类编码
     * @param identity 稳定身份描述（settings / folder name / operation key / schema name）
     * @param fieldChanges 相对于目标 IR 对象的字段路径及处理原因，省略字段值
     */
    public record PreviewChange(String action, String objectId, String kind, String identity,
            List<FieldChange> fieldChanges) {
        public PreviewChange {
            fieldChanges = List.copyOf(fieldChanges);
        }

        public PreviewChange(String action, String objectId, String kind, String identity) {
            this(action, objectId, kind, identity, List.of());
        }
    }

    public record FieldChange(String path, String reason) {
    }

    /**
     * 预览中的冲突条目。
     *
     * @param objectId 关联候选对象 ID，文档级冲突可为 null
     * @param reason   机器可读原因码
     * @param message  说明文本
     */
    public record PreviewConflict(String objectId, String reason, String message) {
    }
}
