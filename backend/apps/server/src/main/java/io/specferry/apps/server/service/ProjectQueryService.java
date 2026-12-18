package io.specferry.apps.server.service;

import io.specferry.apps.server.api.dto.CapabilitiesResponse;
import io.specferry.apps.server.api.dto.LineView;
import io.specferry.apps.server.api.dto.ProjectView;
import io.specferry.apps.server.api.dto.SnapshotResponse;
import io.specferry.apps.server.api.dto.WorkspaceView;

import java.util.List;

/**
 * 项目/协作线只读查询服务（联调入口：项目上下文、有效权限、固定版本快照）。
 */
public interface ProjectQueryService {

    /** 当前主体可见（持有 contract.read）且未归档的项目列表。 */
    List<ProjectView> listProjects(String principalName);

    /** 当前主体为 ACTIVE 成员的空间目录（空间本身 ACTIVE；default 空间排最前）。 */
    List<WorkspaceView> listWorkspaces(String principalName);

    /** 项目的协作线列表（默认排除已归档协作线）；需 contract.read。空项目返回空列表。 */
    List<LineView> listLines(String projectId, String principalName);

    /**
     * 项目的协作线列表。
     *
     * @param includeArchived 是否包含已归档协作线（默认 false）
     */
    default List<LineView> listLines(String projectId, String principalName, boolean includeArchived) {
        return listLines(projectId, principalName);
    }

    /** 当前主体对项目生效的权限动作清单。 */
    CapabilitiesResponse capabilities(String projectId, String principalName);

    /** 协作线固定版本快照；{@code rev} 为空时取最新（空线为 0）。需 contract.read。 */
    SnapshotResponse snapshot(String projectId, String lineId, Long rev, String principalName);

    /**
     * 协作线固定版本快照（支持分页）；先固定 targetRev 再按该 revision 读取，分页期间并发写入
     * 不会混入其他版本。默认实现回退到不分页版本以保持兼容。
     *
     * @param offset 对象偏移（从 0 起，可空表示 0）
     * @param limit  返回对象数量上限（可空表示不限制）
     */
    default SnapshotResponse snapshot(String projectId, String lineId, Long rev, Integer offset, Integer limit,
            String principalName) {
        return snapshot(projectId, lineId, rev, principalName);
    }
}
