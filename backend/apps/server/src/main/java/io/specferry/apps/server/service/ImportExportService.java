package io.specferry.apps.server.service;

import io.specferry.apps.server.api.dto.ImportOpenApiResponse;
import io.specferry.apps.server.api.dto.OpenApiExportFile;
import io.specferry.apps.server.api.dto.OpenApiExportPreview;
import io.specferry.tooling.formats.OpenApiParseException;

/**
 * OpenAPI 导入导出服务（docs/03 §3 FormatCodec 的服务端接线）。
 *
 * <p>导入把 OpenAPI 3.x 文档翻译为一次变更提交（复用「唯一写入口」的版本存储语义）；
 * 导出把协作线活动对象快照重建为 OpenAPI 文档。两条路径分别经 {@code ProjectAccessGuard}
 * 的 {@code contract.write} / {@code contract.read} 授权（docs/04 §2.2）。
 */
public interface ImportExportService {

    /**
     * 导入 OpenAPI 文档为一次变更提交（兼容旧签名，默认拒绝 blocked 级损失）。
     *
     * @param projectId      项目 ID（规范形式的 UUID v4）
     * @param lineId         协作线 ID（规范形式的 UUID v4）
     * @param idempotencyKey 幂等键（UUID），防重复导入
     * @param document       原始文档字节（JSON 或 YAML，按字节自动识别）
     * @param principalName  已认证主体名（登录名），经 {@code UserDirectory} 解析为真实用户 ID
     * @return 生效（或重放）的 revision、根摘要、导入统计与损失报告
     */
    default ImportOpenApiResponse importOpenApi(String projectId, String lineId, String idempotencyKey,
            byte[] document, String principalName) {
        return importOpenApi(projectId, lineId, idempotencyKey, document, principalName, false);
    }

    /**
     * 导入 OpenAPI 文档为一次变更提交。
     *
     * <p>流程：probe 探测 → decode 为 IR 对象集合 → 与现有对象按稳定身份匹配（settings 单例复用、
     * folder/schema 按 name、operation 按 provenance.key 优先其次 method+path），保留既有对象 ID 与
     * manual/examples/tests，仅对变化对象生成 Upsert → 最终对象集业务校验与字段权限检查 →
     * {@code RevisionStore.apply}。blocked 级损失默认拒绝（422），{@code allowLossy=true} 时允许并
     * 在响应 warning 提示。幂等键已存在时按请求摘要判定：同键同体重放原 revision 与原根摘要，
     * 同键异体抛冲突。
     *
     * @param projectId      项目 ID（规范形式的 UUID v4）
     * @param lineId         协作线 ID（规范形式的 UUID v4）
     * @param idempotencyKey 幂等键（UUID），防重复导入
     * @param document       原始文档字节（JSON 或 YAML，按字节自动识别）
     * @param principalName  已认证主体名（登录名），经 {@code UserDirectory} 解析为真实用户 ID
     * @param allowLossy     是否允许存在 blocked 级损失时继续导入
     * @throws OpenApiParseException                                     文档无法按 OpenAPI 3.x 解析（422 MALFORMED_REQUEST，消息带源文档指针）
     * @throws io.specferry.apps.server.service.ChangeValidationException 路径/幂等键非法、文档不含可导入对象、blocked 损失被拒绝、合并冲突或最终对象集非法（422 VALIDATION_FAILED）
     * @throws io.specferry.core.model.revision.RevisionConflict          水位不一致或幂等键冲突（409）
     * @throws io.specferry.core.model.revision.LineNotFoundException     未知协作线且项目已有多条线（404/422）
     * @throws io.specferry.core.policy.AuthenticationFailed              主体名在 identity 表中不存在或账号已停用（401）
     * @throws org.springframework.security.access.AccessDeniedException  RBAC 拒绝（403，docs/04 §2.2）
     * @return 生效（或重放）的 revision、根摘要、导入统计与损失报告
     */
    ImportOpenApiResponse importOpenApi(String projectId, String lineId, String idempotencyKey,
            byte[] document, String principalName, boolean allowLossy);

    /**
     * 带预览基准校验的导入：{@code expectedRev}/{@code planToken} 可选，提供时若当前水位或
     * 合并计划已相对预览漂移则 409（EXPECTED_REV_MISMATCH），要求重新预览。旧实现默认忽略。
     */
    default ImportOpenApiResponse importOpenApi(String projectId, String lineId, String idempotencyKey,
            byte[] document, String principalName, boolean allowLossy, Long expectedRev, String planToken) {
        return importOpenApi(projectId, lineId, idempotencyKey, document, principalName, allowLossy);
    }

    /** 兼容参数顺序变体：allowLossy 位于 principalName 之前，委托到标准签名。 */
    default ImportOpenApiResponse importOpenApi(String projectId, String lineId, String idempotencyKey,
            byte[] document, boolean allowLossy, String principalName) {
        return importOpenApi(projectId, lineId, idempotencyKey, document, principalName, allowLossy);
    }

    /**
     * 导入预览（dry-run，不写库）：复用导入的稳定身份合并计划，返回基准水位、候选变更
     * （add/update/keep）、冲突与损失报告。
     *
     * @param projectId     项目 ID
     * @param lineId        协作线 ID
     * @param document      原始文档字节
     * @param principalName 已认证主体名
     * @return 预览结果；不产生版本、投影或 outbox
     * @throws OpenApiParseException                                      文档无法解析
     * @throws io.specferry.apps.server.service.ChangeValidationException 路径非法或文档不含可导入对象
     * @throws io.specferry.core.policy.AuthenticationFailed             认证失败
     * @throws org.springframework.security.access.AccessDeniedException  RBAC 拒绝
     */
    ImportOpenApiResponse.Preview previewOpenApi(String projectId, String lineId, byte[] document,
            String principalName);

    /**
     * 导出协作线为 OpenAPI 文档。
     *
     * <p>读取当前版本的活动对象快照后经 encode 重建文档；
     * encode 抛 {@link IllegalArgumentException}（前置条件不满足，如 settings 重复、
     * folder 重名）映射为 422 VALIDATION_FAILED。
     *
     * @param projectId     项目 ID（规范形式的 UUID v4）
     * @param lineId        协作线 ID（规范形式的 UUID v4）
     * @param format        输出格式，只接受 {@code json} / {@code yaml}
     * @param principalName 已认证主体名（登录名）
     * @throws io.specferry.apps.server.service.ChangeValidationException 路径非法、format 取值非法或导出前置条件不满足（422）
     * @throws io.specferry.core.policy.AuthenticationFailed              主体名在 identity 表中不存在或账号已停用（401）
     * @throws org.springframework.security.access.AccessDeniedException  RBAC 拒绝（403）
     * @return 文档文本与响应元数据（Content-Type、附件名、blocked 损失条数）
     */
    OpenApiExportFile exportOpenApi(String projectId, String lineId, String format, String principalName);

    OpenApiExportPreview previewExport(String projectId, String lineId, String principalName,
            OpenApiExportPreview.Selection selection);

    OpenApiExportFile exportOpenApi(String projectId, String lineId, String format, String principalName,
            OpenApiExportPreview.Selection selection);
}
