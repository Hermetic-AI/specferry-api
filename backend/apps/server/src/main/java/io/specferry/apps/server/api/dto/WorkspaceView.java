package io.specferry.apps.server.api.dto;

/**
 * 空间目录视图（GET /api/v1/workspaces）：当前主体为 ACTIVE 成员且空间本身 ACTIVE 的空间清单。
 *
 * <p>旧空间未设置展示名时沿用 slug。{@code isDefault} 按既有约定取 {@code slug = 'default'}
 * （与创建项目时缺省空间的选择顺序一致）。{@code canCreateProject} 当前口径为「ACTIVE 空间成员」，
 * 与 createProject 的服务端校验一致；将来若引入独立的 project.create 权限动作，仅改此处判定。
 *
 * @param workspaceId      空间 ID
 * @param slug             空间 slug（全局唯一）
 * @param displayName      展示名
 * @param isDefault        是否为 default 空间
 * @param canCreateProject 当前主体是否可在该空间创建项目
 */
public record WorkspaceView(
        String workspaceId,
        String slug,
        String displayName,
        boolean isDefault,
        boolean canCreateProject) {
}
