package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.ChangeResponse;
import io.specferry.apps.server.api.dto.SyncAckRequestDto;
import io.specferry.apps.server.api.dto.SyncApplyRequestDto;
import io.specferry.apps.server.api.dto.SyncBindingRequestDto;
import io.specferry.apps.server.api.dto.SyncBindingResponse;
import io.specferry.apps.server.api.dto.SyncBindingUpdateRequestDto;
import io.specferry.apps.server.api.dto.SyncPlanRequestDto;
import io.specferry.apps.server.api.dto.SyncPlanResponse;
import io.specferry.apps.server.api.dto.SyncRunResponse;
import io.specferry.apps.server.service.SyncService;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Git 双向同步入口（docs/01 §5「同步协议与恢复」）。
 *
 * <p>只做 HTTP 形态适配：请求体经 Bean Validation 校验后原样交给 {@link SyncService}；
 * 授权（{@code project.sync}）、绑定存在性核对、字段级写权限与对象集业务校验、防漂移校验、
 * 幂等 run 与基线推进都在 service 与同步存储中完成。apply 响应的根摘要是服务端独立计算的，
 * 客户端自行比对。
 */
@RestController
public class SyncController {

    public static final String PATH_BINDINGS = "/api/v1/sync/bindings";

    public static final String PATH_BINDING = "/api/v1/sync/bindings/{bindingId}";

    public static final String PATH_BINDING_DISABLE = "/api/v1/sync/bindings/{bindingId}/disable";

    public static final String PATH_PLAN = "/api/v1/sync/plan";

    public static final String PATH_APPLY = "/api/v1/sync/apply";

    public static final String PATH_ACK = "/api/v1/sync/ack";

    public static final String PATH_RUN = "/api/v1/sync/runs/{runId}";

    public static final String PATH_RUN_ABANDON = "/api/v1/sync/runs/{runId}/abandon";

    private final SyncService syncService;

    public SyncController(SyncService syncService) {
        this.syncService = syncService;
    }

    /**
     * 建立同步绑定（幂等：同唯一键存在即返回现有绑定）。
     *
     * @param request        请求体（项目、线、ref、子目录）
     * @param authentication 已认证主体（安全链保证存在）
     * @return 绑定视图（含基线与代次）
     */
    @PostMapping(PATH_BINDINGS)
    public SyncBindingResponse bind(
            @Valid @RequestBody SyncBindingRequestDto request,
            Authentication authentication) {
        return syncService.createBinding(request, authentication.getName());
    }

    /**
     * 列出项目（及可选协作线）下的绑定，含已禁用绑定。
     *
     * @param projectId      项目 ID
     * @param lineId         协作线 ID，可空（为空时列出项目全部绑定）
     * @param authentication 已认证主体
     * @return 绑定视图列表
     */
    @GetMapping(PATH_BINDINGS)
    public List<SyncBindingResponse> listBindings(
            @RequestParam(name = "projectId") String projectId,
            @RequestParam(name = "lineId", required = false) String lineId,
            Authentication authentication) {
        return syncService.listBindings(projectId, lineId, authentication.getName());
    }

    /**
     * 查询单个绑定详情（含已禁用绑定）；不存在 404。
     *
     * @param bindingId      绑定内部标识
     * @param authentication 已认证主体
     * @return 绑定视图
     */
    @GetMapping(PATH_BINDING)
    public SyncBindingResponse getBinding(
            @PathVariable String bindingId,
            Authentication authentication) {
        return syncService.getBinding(bindingId, authentication.getName());
    }

    /**
     * 更新绑定的 Git 引用与仓库内子目录（至少提供 ref 或 subdir 之一）；目标改变时重置基线并递增代次。
     * 已禁用绑定或 ref/subdir 唯一键冲突返回 409 BASE_EXPIRED。
     *
     * @param bindingId      绑定内部标识
     * @param request        更新请求（ref/subdir）
     * @param authentication 已认证主体
     * @return 更新后的绑定视图
     */
    @PatchMapping(PATH_BINDING)
    public SyncBindingResponse updateBinding(
            @PathVariable String bindingId,
            @Valid @RequestBody SyncBindingUpdateRequestDto request,
            Authentication authentication) {
        return syncService.updateBinding(bindingId, request, authentication.getName());
    }

    /**
     * 禁用（解绑）一个绑定；幂等。禁用后该绑定的 plan/apply/ack 一律 409 拒绝。
     *
     * @param bindingId      绑定内部标识
     * @param authentication 已认证主体
     * @return 禁用后的绑定视图
     */
    @DeleteMapping(PATH_BINDING)
    public SyncBindingResponse disableBinding(
            @PathVariable String bindingId,
            Authentication authentication) {
        return syncService.disableBinding(bindingId, authentication.getName());
    }

    /**
     * 禁用（解绑）一个绑定（POST 形态，便于不便发送 DELETE 的客户端）。
     */
    @PostMapping(PATH_BINDING_DISABLE)
    public SyncBindingResponse disableBindingPost(
            @PathVariable String bindingId,
            Authentication authentication) {
        return syncService.disableBinding(bindingId, authentication.getName());
    }

    /**
     * 生成同步计划：冻结远端水位，返回绑定基线到该水位的差量。
     *
     * @param request        请求体（项目、线）
     * @param authentication 已认证主体（安全链保证存在）
     * @return 计划（含防漂移令牌与差量；绑定不存在 404）
     */
    @PostMapping(PATH_PLAN)
    public SyncPlanResponse plan(
            @Valid @RequestBody SyncPlanRequestDto request,
            Authentication authentication) {
        return syncService.plan(request, authentication.getName());
    }

    /**
     * 应用一次同步：单事务落库，返回服务端独立计算的 revision 与根摘要。
     *
     * @param request        请求体（含 runId、防漂移凭据与合并结果）
     * @param authentication 已认证主体（安全链保证存在）
     * @return revision、根摘要与是否幂等重放
     */
    @PostMapping(PATH_APPLY)
    public ChangeResponse apply(
            @Valid @RequestBody SyncApplyRequestDto request,
            Authentication authentication) {
        return syncService.apply(request, authentication.getName());
    }

    /**
     * 确认一次已提交的 run：推进绑定基线并递增代次（幂等）。
     *
     * @param request        请求体（runId 与确认的结果对）
     * @param authentication 已认证主体（安全链保证存在）
     * @return 新基线下的绑定视图
     */
    @PostMapping(PATH_ACK)
    public SyncBindingResponse ack(
            @Valid @RequestBody SyncAckRequestDto request,
            Authentication authentication) {
        return syncService.ack(request, authentication.getName());
    }

    /**
     * 按 runId 查询同步 run（崩溃恢复入口）。
     *
     * @param runId         run 身份
     * @param authentication 已认证主体（安全链保证存在）
     * @return run 视图；查不到 404
     */
    @GetMapping(PATH_RUN)
    public SyncRunResponse run(@PathVariable String runId, Authentication authentication) {
        return syncService.run(runId, authentication.getName());
    }

    /**
     * 放弃一个待确认 run（PLANNED/DB_APPLIED → ABANDONED），阻止后续 ACK。
     *
     * @param runId         run 身份
     * @param authentication 已认证主体
     * @return 放弃后的 run 视图
     */
    @PostMapping(PATH_RUN_ABANDON)
    public SyncRunResponse abandonRun(@PathVariable String runId, Authentication authentication) {
        return syncService.abandonRun(runId, authentication.getName());
    }
}
