package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.ChangeResponse;
import io.specferry.apps.server.api.dto.LineDiagnosticsResponse;
import io.specferry.apps.server.api.dto.RepairDuplicateSettingsRequestDto;
import io.specferry.apps.server.service.LineDiagnosticsService;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * 协作线诊断入口（09-B01/10-B01）。
 *
 * <p>只做 HTTP 形态适配：GET 只读诊断当前活动对象中的重复 SETTINGS 与结构异常；POST 修复在用户
 * 确认保留对象后构造一次普通变更（删除其余重复 SETTINGS），委托 {@code ChangeService} 产生新
 * revision。认证主体与业务校验在 service 层完成。
 */
@RestController
public class LineDiagnosticsController {

    /** 只读诊断端点。 */
    public static final String PATH = "/api/v1/projects/{projectId}/lines/{lineId}/diagnostics";

    /** 清理重复 SETTINGS 的修复端点。 */
    public static final String PATH_REPAIR_DUPLICATE_SETTINGS = PATH + "/repair-duplicate-settings";

    /** 与变更提交共用同一幂等键请求头。 */
    public static final String IDEMPOTENCY_KEY_HEADER = ChangeController.IDEMPOTENCY_KEY_HEADER;

    private final LineDiagnosticsService lineDiagnosticsService;

    public LineDiagnosticsController(LineDiagnosticsService lineDiagnosticsService) {
        this.lineDiagnosticsService = lineDiagnosticsService;
    }

    /**
     * 只读诊断协作线：返回水位、根摘要、健康状态与冲突列表。
     *
     * @param projectId      项目 ID
     * @param lineId         协作线 ID
     * @param authentication 已认证主体（安全链保证存在）
     * @return 诊断结果；项目不存在 422，协作线不存在 404，无权 403
     */
    @GetMapping(PATH)
    public LineDiagnosticsResponse diagnose(
            @PathVariable String projectId,
            @PathVariable String lineId,
            Authentication authentication) {
        return lineDiagnosticsService.diagnose(projectId, lineId, authentication.getName());
    }

    /**
     * 清理重复 SETTINGS：保留 keepObjectId，删除其余活动 SETTINGS 并产生新 revision。
     *
     * @param projectId      项目 ID
     * @param lineId         协作线 ID
     * @param idempotencyKey 幂等键，必填
     * @param request        请求体（keepObjectId 与 expectedRev）
     * @param authentication 已认证主体（安全链保证存在）
     * @return 变更响应（含 rev/rootHash/replay/currentRev）
     */
    @PostMapping(PATH_REPAIR_DUPLICATE_SETTINGS)
    public ChangeResponse repairDuplicateSettings(
            @PathVariable String projectId,
            @PathVariable String lineId,
            @RequestHeader(IDEMPOTENCY_KEY_HEADER) String idempotencyKey,
            @Valid @RequestBody RepairDuplicateSettingsRequestDto request,
            Authentication authentication) {
        return lineDiagnosticsService.repairDuplicateSettings(projectId, lineId, idempotencyKey, request,
                authentication.getName());
    }
}
