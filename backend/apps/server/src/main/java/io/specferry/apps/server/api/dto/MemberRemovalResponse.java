package io.specferry.apps.server.api.dto;

/**
 * 移除项目成员响应（P1-04）。
 *
 * @param projectId 项目 ID
 * @param userId    目标用户 ID
 * @param removed   是否实际删除了项目作用域绑定；目标只有 workspace 作用域绑定时为 false（幂等）
 */
public record MemberRemovalResponse(String projectId, String userId, boolean removed) {
}
