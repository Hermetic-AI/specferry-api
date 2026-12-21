package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.ImportOpenApiResponse;
import io.specferry.apps.server.api.dto.OpenApiExportFile;
import io.specferry.apps.server.api.dto.OpenApiExportPreview;
import io.specferry.apps.server.service.ImportExportService;
import io.specferry.apps.server.service.ChangeValidationException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * OpenAPI 导入导出入口（docs/03 §3 FormatCodec 的服务端接线）。
 *
 * <p>只做 HTTP 形态适配：导入按原始字节转发（JSON/YAML 由 codec 按内容探测，Content-Type
 * 不参与判定），导出按 service 返回的元数据写出下载响应；业务规则（鉴权、解析、幂等、
 * 版本写入）都在 {@link ImportExportService} 与版本存储中完成。
 */
@RestController
public class ImportExportController {

    public static final String PATH_IMPORT = "/api/v1/projects/{projectId}/lines/{lineId}/import/openapi";

    /** 导入预览（dry-run，不写库）：返回基准 rev、add/update/keep、冲突与损失。 */
    public static final String PATH_IMPORT_PREVIEW = PATH_IMPORT + "/preview";

    public static final String PATH_EXPORT = "/api/v1/projects/{projectId}/lines/{lineId}/export/openapi";

    /** 与变更提交共用同一幂等键请求头。 */
    public static final String IDEMPOTENCY_KEY_HEADER = ChangeController.IDEMPOTENCY_KEY_HEADER;

    /** 导出后仍需核对的损失条目数，明细由预览提供。 */
    public static final String EXPORT_WARNINGS_HEADER = "X-Specferry-Export-Warnings";

    private static final String HEADER_CONTENT_DISPOSITION = "Content-Disposition";

    private final ImportExportService importExportService;

    // 仅供迁移期间显式启用，默认部署拒绝未预览的写入。
    @org.springframework.beans.factory.annotation.Value("${specferry.import.allow-legacy-unreviewed:false}")
    private boolean allowLegacyUnreviewed;

    public ImportExportController(ImportExportService importExportService) {
        this.importExportService = importExportService;
    }

    /**
     * 导入 OpenAPI 文档为一次变更提交。
     *
     * <p>请求体为原始文档字节（JSON 或 YAML，按字节探测，Content-Type application/json 或
     * application/yaml 均接受）；幂等键防重复导入。所有 HTTP 写入必须同时提供预览水位与计划令牌。
     *
     * @param projectId      项目 ID
     * @param lineId         协作线 ID
     * @param idempotencyKey 幂等键，必填
     * @param body           原始文档字节
     * @param authentication 已认证主体（安全链保证存在）
     * @return revision、导入统计与损失报告
     */
    @PostMapping(value = PATH_IMPORT)
    public ImportOpenApiResponse importOpenApi(
            @PathVariable String projectId,
            @PathVariable String lineId,
            @RequestHeader(IDEMPOTENCY_KEY_HEADER) String idempotencyKey,
            @RequestParam(name = "allowLossy", defaultValue = "false") boolean allowLossy,
            @RequestParam(name = "expectedRev", required = false) Long expectedRev,
            @RequestParam(name = "planToken", required = false) String planToken,
            @RequestBody byte[] body,
            Authentication authentication) {
        // B01 旧客户端可能完全不带预览参数，此时服务端固定读取版本并以同一版本提交。
        boolean hasPreview = expectedRev != null || planToken != null;
        if ((!allowLegacyUnreviewed || hasPreview) && (expectedRev == null || planToken == null || planToken.isBlank())) {
            throw new ChangeValidationException("planToken", "预览确认须同时携带 expectedRev 和 planToken");
        }
        return importExportService.importOpenApi(projectId, lineId, idempotencyKey, body,
                authentication.getName(), allowLossy, expectedRev, planToken);
    }

    /**
     * 导入预览（dry-run）：解析文档并与现有对象做稳定身份合并，返回基准 rev、候选变更
     * （add/update/keep）、冲突与损失；不写库、不需要幂等键。
     *
     * @param projectId      项目 ID
     * @param lineId         协作线 ID
     * @param body           原始文档字节
     * @param authentication 已认证主体（安全链保证存在）
     * @return 预览结果
     */
    @PostMapping(value = PATH_IMPORT_PREVIEW)
    public ImportOpenApiResponse.Preview previewImportOpenApi(
            @PathVariable String projectId,
            @PathVariable String lineId,
            @RequestBody byte[] body,
            Authentication authentication) {
        return importExportService.previewOpenApi(projectId, lineId, body, authentication.getName());
    }

    /**
     * 导出协作线为 OpenAPI 文档下载。
     *
     * @param projectId      项目 ID
     * @param lineId         协作线 ID
     * @param format         输出格式，json（默认）或 yaml
     * @param authentication 已认证主体（安全链保证存在）
     * @return 无冲突时返回文档文本，有冲突时要求先预览并选择保留对象
     */
    @GetMapping(PATH_EXPORT)
    public ResponseEntity<String> exportOpenApi(
            @PathVariable String projectId,
            @PathVariable String lineId,
            @RequestParam(name = "format", defaultValue = "json") String format,
            Authentication authentication) {
        return download(importExportService.exportOpenApi(projectId, lineId, format, authentication.getName()));
    }

    @GetMapping(PATH_EXPORT + "/preview")
    public OpenApiExportPreview previewExport(@PathVariable String projectId,
            @PathVariable String lineId, Authentication authentication) {
        return importExportService.previewExport(projectId, lineId, authentication.getName(), null);
    }

    @PostMapping(PATH_EXPORT + "/preview")
    public OpenApiExportPreview previewSelection(@PathVariable String projectId,
            @PathVariable String lineId, @RequestBody OpenApiExportPreview.Selection selection,
            Authentication authentication) {
        return importExportService.previewExport(projectId, lineId, authentication.getName(), selection);
    }

    @PostMapping(PATH_EXPORT)
    public ResponseEntity<String> exportSelection(@PathVariable String projectId,
            @PathVariable String lineId, @RequestBody OpenApiExportPreview.Selection selection,
            @RequestParam(name = "format", defaultValue = "json") String format, Authentication authentication) {
        return download(importExportService.exportOpenApi(projectId, lineId, format, authentication.getName(), selection));
    }

    private static ResponseEntity<String> download(OpenApiExportFile file) {
        ResponseEntity.BodyBuilder response = ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(file.contentType()))
                .header(HEADER_CONTENT_DISPOSITION, "attachment; filename=\"" + file.filename() + "\"");
        if (file.warningCount() > 0) {
            response.header(EXPORT_WARNINGS_HEADER, String.valueOf(file.warningCount()));
        }
        return response.body(file.body());
    }
}
