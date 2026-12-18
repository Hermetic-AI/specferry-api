package io.specferry.apps.server.service;

import io.specferry.apps.server.api.dto.ChangeResponse;
import io.specferry.apps.server.api.dto.SyncAckRequestDto;
import io.specferry.apps.server.api.dto.SyncApplyRequestDto;
import io.specferry.apps.server.api.dto.SyncBindingRequestDto;
import io.specferry.apps.server.api.dto.SyncBindingResponse;
import io.specferry.apps.server.api.dto.SyncBindingUpdateRequestDto;
import io.specferry.apps.server.api.dto.SyncPlanRequestDto;
import io.specferry.apps.server.api.dto.SyncPlanResponse;
import io.specferry.apps.server.api.dto.SyncRunResponse;

import java.util.List;

/**
 * Git 双向同步服务（docs/01 §5「同步协议与恢复」）。
 *
 * <p>把 HTTP 请求翻译为 {@code SyncStore} 调用：鉴权（docs/04 §2.2 的 {@code project.sync}）、
 * 绑定存在性核对（404）、操作与冲突登记的解析，字段级写权限与最终对象集业务校验，防漂移校验与
 * 基线推进由存储在单事务内完成。
 */
public interface SyncService {

    /**
     * 建立 Git 仓库与协作线的绑定；幂等，唯一键已存在即返回现有绑定。创建者记入 sync_binding.created_by。
     *
     * @param request       请求体（项目、线、ref、子目录）
     * @param principalName 已认证主体名（登录名）
     * @return 绑定视图（含基线与代次）
     */
    SyncBindingResponse createBinding(SyncBindingRequestDto request, String principalName);

    /**
     * 列出项目（及可选协作线）下的绑定，含已禁用绑定。
     *
     * @param projectId     项目 ID
     * @param lineId        协作线 ID，可空（为空时列出项目全部绑定）
     * @param principalName 已认证主体名
     */
    List<SyncBindingResponse> listBindings(String projectId, String lineId, String principalName);

    /**
     * 查询单个绑定详情（含已禁用绑定）。
     *
     * @param bindingId     绑定内部标识
     * @param principalName 已认证主体名
     * @throws SyncBindingNotFoundException 绑定不存在（404）
     */
    SyncBindingResponse getBinding(String bindingId, String principalName);

    /**
     * 更新绑定的 Git 引用与仓库内子目录（至少提供 ref 或 subdir 之一）；目标改变时重置基线并递增代次。
     *
     * @param bindingId     绑定内部标识
     * @param request       更新请求（ref/subdir 均可空，但不能同时省略）
     * @param principalName 已认证主体名
     * @throws SyncBindingNotFoundException 绑定不存在（404）
     * @throws ChangeValidationException    ref 为空白或两项均未提供（422）
     * @throws io.specferry.core.model.sync.SyncConflictException 绑定已禁用或 ref/subdir 唯一键冲突（409）
     */
    SyncBindingResponse updateBinding(String bindingId, SyncBindingUpdateRequestDto request, String principalName);

    /**
     * 禁用（解绑）一个绑定；幂等。禁用后该绑定的 plan/apply/ack 一律 409 拒绝。
     *
     * @param bindingId     绑定内部标识
     * @param principalName 已认证主体名
     * @throws SyncBindingNotFoundException 绑定不存在（404）
     */
    SyncBindingResponse disableBinding(String bindingId, String principalName);

    /**
     * 生成同步计划：冻结远端水位并返回绑定基线到该水位的差量。
     *
     * @throws io.specferry.apps.server.service.SyncBindingNotFoundException 绑定不存在（404）
     * @throws io.specferry.core.model.sync.SyncConflictException            绑定已禁用或基线过期（409 BASE_EXPIRED）
     */
    SyncPlanResponse plan(SyncPlanRequestDto request, String principalName);

    /**
     * 应用一次同步：字段权限与业务校验通过后，单事务内落库并返回服务端独立计算的 revision 与根摘要。
     *
     * @throws io.specferry.apps.server.service.SyncBindingNotFoundException 绑定不存在（404）
     * @throws io.specferry.apps.server.service.ChangeValidationException   输入或最终对象集业务校验失败（422）
     * @throws io.specferry.core.model.sync.SyncConflictException           基线过期、绑定禁用、run 异输入/已放弃等（409 BASE_EXPIRED）
     * @throws io.specferry.core.model.revision.RevisionConflict            水位/摘要前置条件不满足等（409/422）
     */
    ChangeResponse apply(SyncApplyRequestDto request, String principalName);

    /**
     * 确认一次已提交的 run：推进绑定基线并递增代次。
     *
     * @throws io.specferry.apps.server.service.SyncBindingNotFoundException 绑定不存在（404）
     * @throws io.specferry.core.model.sync.SyncConflictException           run 不存在/已放弃或绑定已禁用（409 BASE_EXPIRED）
     */
    SyncBindingResponse ack(SyncAckRequestDto request, String principalName);

    /**
     * 按 runId 查询同步 run 视图（崩溃恢复入口）。
     *
     * @throws io.specferry.apps.server.service.SyncRunNotFoundException run 不存在（404）
     */
    SyncRunResponse run(String runId, String principalName);

    /**
     * 放弃一个待确认 run（PLANNED/DB_APPLIED → ABANDONED），阻止后续 ACK。
     *
     * @throws io.specferry.apps.server.service.SyncRunNotFoundException run 不存在（404）
     * @throws io.specferry.core.model.sync.SyncConflictException       run 状态不可放弃（409）
     */
    SyncRunResponse abandonRun(String runId, String principalName);
}
