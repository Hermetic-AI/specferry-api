package io.specferry.apps.server.auth;

import io.specferry.core.model.ObjectId;

/**
 * 引导码兑换服务（docs/04 §1 生命周期）：校验一次性引导码 → 创建实例管理员与默认空间 →
 * 写入内置角色与绑定 → 标记已用。
 *
 * <p>{@code AdminTool bootstrap} 生成引导码；本服务负责兑换。两侧共用 {@link AuthSchema} 常量。
 */
public interface BootstrapService {

    /** 注册普通账号，不授予空间或项目权限。 */
    void register(String username, String password);

    /** 仅全新实例创建默认管理员，已有账号时不改写。 */
    boolean createDefaultAdmin(String password);

    /**
     * 实例当前是否存在管理员（绑定内置 admin 角色的主体）。
     */
    boolean hasInstanceAdmin();

    /**
     * 兑换引导码，创建实例管理员、默认空间与内置角色。
     *
     * @param command 兑换请求
     * @return 创建结果
     * @throws BootstrapCodeInvalidException  引导码无效、已过期或已使用（401）
     * @throws BootstrapAlreadyDoneException  实例已存在管理员（409）
     * @throws BootstrapRequestException      登录名已存在等请求级校验失败（422）
     */
    BootstrapResult redeem(BootstrapCommand command);

    /**
     * @param code        一次性引导码（AdminTool 生成，明文只出现一次）
     * @param username    实例管理员登录名
     * @param password    密码（至少 3 位）
     * @param displayName 展示名
     */
    record BootstrapCommand(String code, String username, String password, String displayName) {
    }

    /**
     * @param userId      创建的管理员用户 ID
     * @param username    登录名
     * @param displayName 展示名
     * @param workspaceId 默认空间 ID
     */
    record BootstrapResult(ObjectId userId, String username, String displayName, ObjectId workspaceId) {
    }
}
