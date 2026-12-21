package io.specferry.apps.server.auth;

import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.Action;

/**
 * 写操作前的 RBAC 守卫（docs/04 §2.2：写请求提交前重新授权）。
 *
 * <p>由 {@code ChangeServiceImpl} 等服务在调用存储之前执行；拒绝时审计并抛出
 * {@code AccessDeniedException}（现有 403 映射直接生效）。
 */
public interface ProjectAccessGuard {

    /**
     * 校验主体可对项目执行 {@code contract.write}。
     *
     * @param projectId 目标项目
     * @param actorId   提交主体（已解析的真实用户 ID）
     * @throws org.springframework.security.access.AccessDeniedException 拒绝时抛出（403）
     */
    void checkContractWrite(ObjectId projectId, ObjectId actorId);

    /**
     * 校验主体可对项目执行 {@code contract.read}（导出等快照读取场景，docs/04 §2.1）。
     *
     * <p>以 default 方法向后兼容既有实现：默认放宽为复用写授权口径（持有 {@code contract.write}
     * 的主体必然可读）；具备 {@code PolicyProvider} 的实现（如 {@code JdbcProjectAccessGuard}）
     * 按真实 {@code contract.read} 动作判定并审计拒绝。
     *
     * @param projectId 目标项目
     * @param actorId   提交主体（已解析的真实用户 ID）
     * @throws org.springframework.security.access.AccessDeniedException 拒绝时抛出（403）
     */
    default void checkContractRead(ObjectId projectId, ObjectId actorId) {
        checkContractWrite(projectId, actorId);
    }

    /** 导出前同时检查项目与协作线的归档状态。 */
    default void checkLineRead(ObjectId projectId, ObjectId lineId, ObjectId actorId) {
        checkContractRead(projectId, actorId);
    }

    /**
     * 校验主体可对项目执行指定动作（docs/04 §2.2）。供 Git 同步（{@link Action#PROJECT_SYNC}）
     * 等按权限码直接判定的入口使用；拒绝时审计并抛 403。
     *
     * @param projectId 目标项目
     * @param actorId   提交主体（已解析的真实用户 ID）
     * @param action    目标动作（权限码受控清单）
     * @throws org.springframework.security.access.AccessDeniedException 拒绝时抛出（403）
     */
    void authorize(ObjectId projectId, ObjectId actorId, Action action);
}
