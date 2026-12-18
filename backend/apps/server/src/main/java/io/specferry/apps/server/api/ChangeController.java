package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.ChangeRequestDto;
import io.specferry.apps.server.api.dto.ChangeResponse;
import io.specferry.apps.server.service.ChangeService;
import jakarta.validation.Valid;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 变更提交入口：docs/01 §4「唯一写入口」。
 *
 * <p>只做参数校验与转发：请求体经 Bean Validation 校验后原样交给 {@link ChangeService}，
 * 业务规则（ID 解析、操作构建、幂等判定、水位冲突）都在 service 与版本存储中完成。
 */
@RestController
public class ChangeController {

    public static final String PATH = "/api/v1/projects/{projectId}/lines/{lineId}/changes";

    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";

    private final ChangeService changeService;

    public ChangeController(ChangeService changeService) {
        this.changeService = changeService;
    }

    /**
     * 提交一次变更。
     *
     * @param projectId      项目 ID
     * @param lineId         协作线 ID
     * @param idempotencyKey 幂等键，必填
     * @param request        请求体
     * @param authentication 已认证主体（安全链保证存在）
     * @return 生效（或幂等重放）的 revision 与根摘要
     */
    @PostMapping(PATH)
    public ChangeResponse submit(
            @PathVariable String projectId,
            @PathVariable String lineId,
            @RequestHeader(IDEMPOTENCY_KEY_HEADER) String idempotencyKey,
            @Valid @RequestBody ChangeRequestDto request,
            Authentication authentication) {
        return changeService.submit(projectId, lineId, idempotencyKey, request, authentication.getName());
    }
}
