package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.AuditPageResponse;
import io.specferry.apps.server.service.AuditQueryService;
import io.specferry.apps.server.service.ChangeValidationException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.format.DateTimeParseException;

/**
 * 审计查询入口（P1-04）：按项目/空间、主体、动作、资源、追踪号与时间区间分页检索。
 *
 * <p>只做参数绑定：授权（指定项目走 {@code audit.read}，否则要求空间 ACTIVE 成员 + workspace
 * 作用域 {@code audit.read}）、参数校验与参数化 SQL 都在 service 内完成。时间参数使用 ISO-8601
 * Instant 文本（如 {@code 2026-01-01T00:00:00Z}），非法格式返回 422 字段错误。
 */
@RestController
public class AuditController {

    public static final String PATH_AUDITS = "/api/v1/audits";

    private final AuditQueryService auditQueryService;

    public AuditController(AuditQueryService auditQueryService) {
        this.auditQueryService = auditQueryService;
    }

    /**
     * 分页查询审计事件。
     *
     * @param projectId      项目 ID（可空；指定时按项目授权）
     * @param workspaceId    空间 ID（可空；未指定 projectId 时为空取默认空间）
     * @param actorId        主体用户 ID（可空）
     * @param action         动作编码（可空）
     * @param resourceType   资源类型（可空）
     * @param resourceId     资源 ID（可空）
     * @param traceId        追踪 ID（可空）
     * @param from           起始时间（ISO Instant，含，可空）
     * @param to             结束时间（ISO Instant，含，可空）
     * @param page           页码（默认 0）
     * @param size           每页大小（默认 20，最大 100）
     * @param authentication 已认证主体
     * @return 分页结果 {items,total,page,size}
     */
    @GetMapping(PATH_AUDITS)
    public AuditPageResponse listAudits(
            @RequestParam(name = "projectId", required = false) String projectId,
            @RequestParam(name = "workspaceId", required = false) String workspaceId,
            @RequestParam(name = "actorId", required = false) String actorId,
            @RequestParam(name = "action", required = false) String action,
            @RequestParam(name = "resourceType", required = false) String resourceType,
            @RequestParam(name = "resourceId", required = false) String resourceId,
            @RequestParam(name = "traceId", required = false) String traceId,
            @RequestParam(name = "from", required = false) String from,
            @RequestParam(name = "to", required = false) String to,
            @RequestParam(name = "page", required = false, defaultValue = "0") int page,
            @RequestParam(name = "size", required = false, defaultValue = "20") int size,
            Authentication authentication) {
        return auditQueryService.query(new AuditQueryService.AuditFilter(
                projectId, workspaceId, actorId, action, resourceType, resourceId, traceId,
                parseInstant(from, "from"), parseInstant(to, "to"), page, size), authentication.getName());
    }

    /** 解析 ISO-8601 Instant 查询参数；空串视为未提供，非法格式映射为 422 字段错误。 */
    private static Instant parseInstant(String value, String field) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw new ChangeValidationException(field, "必须是 ISO-8601 时间，如 2026-01-01T00:00:00Z");
        }
    }
}
