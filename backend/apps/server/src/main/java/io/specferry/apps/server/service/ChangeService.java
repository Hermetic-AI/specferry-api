package io.specferry.apps.server.service;

import io.specferry.apps.server.api.dto.ChangeRequestDto;
import io.specferry.apps.server.api.dto.ChangeResponse;

/**
 * 变更提交服务（docs/01 §4「唯一写入口」）。
 *
 * <p>所有写入都经由本服务翻译为版本存储命令：解析路径与幂等键、构建操作列表、计算请求语义摘要，
 * 再交由 {@code RevisionStore} 在单个事务内完成水位校验与版本写入；幂等重试在这里先行判定。
 */
public interface ChangeService {

    /**
     * 提交一次变更。
     *
     * @param projectId      项目 ID（规范形式的 UUID v4）
     * @param lineId         协作线 ID（规范形式的 UUID v4）
     * @param idempotencyKey 幂等键（UUID），同键同体重放原 revision，同键异体冲突
     * @param request        请求体，含 {@code expectedRev} 与操作列表
     * @param principalName  已认证主体名（登录名），经 {@code UserDirectory} 解析为 identity 表中的真实用户 ID
     * @throws io.specferry.core.policy.AuthenticationFailed          主体名在 identity 表中不存在或账号已停用（401）
     * @throws org.springframework.security.access.AccessDeniedException RBAC 拒绝（403，docs/04 §2.2）
     * @return 生效（或重放）的 revision 与根摘要
     * @throws io.specferry.apps.server.service.ChangeValidationException 路径、幂等键或操作内容非法
     * @throws io.specferry.core.model.revision.RevisionConflict         水位/摘要前置条件不满足、目标不存在或幂等键冲突
     */
    ChangeResponse submit(String projectId, String lineId, String idempotencyKey, ChangeRequestDto request,
            String principalName);
}
