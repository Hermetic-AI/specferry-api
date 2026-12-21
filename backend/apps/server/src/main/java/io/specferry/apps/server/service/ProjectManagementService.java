package io.specferry.apps.server.service;

import io.specferry.apps.server.api.dto.LineNameRequestDto;
import io.specferry.apps.server.api.dto.LineView;
import io.specferry.apps.server.api.dto.ProjectArchiveResponse;
import io.specferry.apps.server.api.dto.ProjectCreateRequestDto;
import io.specferry.apps.server.api.dto.ProjectCreatedResponse;
import io.specferry.apps.server.api.dto.ProjectUpdateRequestDto;
import io.specferry.apps.server.api.dto.ProjectView;

/**
 * 项目与协作线生命周期管理（P1-03）：创建、修改、归档/恢复，以及协作线建线/改名/归档。
 *
 * <p>所有写操作均落审计（project/line 资源）；授权口径：项目资料/归档/恢复要求
 * {@code member.manage}（项目 owner 亦可），协作线管理要求 {@code contract.write}。
 */
public interface ProjectManagementService {

    /**
     * 创建项目并原子创建默认协作线 main（head_rev=0、空线根）。
     *
     * <p>同空间 slug 已存在时返回 409 PROJECT_CONFLICT（明确拒绝重复创建，不做静默幂等）。
     *
     * @param request       请求体（workspaceId 可空、slug、displayName 可空）
     * @param principalName 已认证主体名
     * @return 项目资料与默认协作线初始水位
     */
    ProjectCreatedResponse createProject(ProjectCreateRequestDto request, String principalName);

    /**
     * 修改项目展示名/slug；归档项目拒绝修改（409 PROJECT_ARCHIVED）。
     *
     * @param projectId     项目 ID
     * @param request       请求体（displayName 与 slug 至少一个）
     * @param principalName 已认证主体名
     * @return 更新后的项目视图
     */
    ProjectView updateProject(String projectId, ProjectUpdateRequestDto request, String principalName);

    /**
     * 归档项目：统计并返回关联同步绑定数与发布任务数，置 state=ARCHIVED 与 archived_at。
     *
     * @param projectId     项目 ID
     * @param principalName 已认证主体名
     * @return 归档结果（幂等：已归档时返回原归档时间与统计）
     */
    ProjectArchiveResponse archiveProject(String projectId, String principalName);

    /**
     * 恢复已归档项目为 ACTIVE 并清空 archived_at。
     *
     * @param projectId     项目 ID
     * @param principalName 已认证主体名
     * @return 恢复后的项目视图
     */
    ProjectView restoreProject(String projectId, String principalName);

    /** 逻辑删除已归档项目，保留历史数据与审计。 */
    void deleteProject(String projectId, String principalName);

    /**
     * 在项目下创建协作线（head_rev=0、空线根）；同项目重名 409 LINE_CONFLICT。
     *
     * @param projectId     项目 ID
     * @param request       请求体（name）
     * @param principalName 已认证主体名
     * @return 新协作线视图
     */
    LineView createLine(String projectId, LineNameRequestDto request, String principalName);

    /**
     * 协作线改名；重名 409 LINE_CONFLICT，归档线 409 LINE_ARCHIVED。
     *
     * @param projectId     项目 ID
     * @param lineId        协作线 ID
     * @param request       请求体（name）
     * @param principalName 已认证主体名
     * @return 更新后的协作线视图
     */
    LineView renameLine(String projectId, String lineId, LineNameRequestDto request, String principalName);

    /**
     * 归档协作线：设置 archived_at，归档后不允许新写入/改名/快照读取。
     *
     * @param projectId     项目 ID
     * @param lineId        协作线 ID
     * @param principalName 已认证主体名
     * @return 归档后的协作线视图（幂等）
     */
    LineView archiveLine(String projectId, String lineId, String principalName);
}
