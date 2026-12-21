package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.CapabilitiesResponse;
import io.specferry.apps.server.api.dto.LineNameRequestDto;
import io.specferry.apps.server.api.dto.LineView;
import io.specferry.apps.server.api.dto.ProjectArchiveResponse;
import io.specferry.apps.server.api.dto.ProjectCreateRequestDto;
import io.specferry.apps.server.api.dto.ProjectCreatedResponse;
import io.specferry.apps.server.api.dto.ProjectUpdateRequestDto;
import io.specferry.apps.server.api.dto.ProjectView;
import io.specferry.apps.server.api.dto.SnapshotResponse;
import io.specferry.apps.server.api.dto.WorkspaceView;
import io.specferry.apps.server.service.ProjectManagementService;
import io.specferry.apps.server.service.ProjectQueryService;
import jakarta.validation.Valid;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 项目与协作线入口：只读查询（工作台联调读接口）与生命周期管理（P1-03）。
 *
 * <p>只做 HTTP 形态适配：主体经 {@code Authentication} 传入，权限与数据归属在 service 内校验。
 * 快照端点支持 {@code offset/limit} 分页与 {@code If-None-Match} 条件请求（ETag 取根摘要，
 * 命中返回 304 空体）。
 */
@RestController
public class ProjectController {

    public static final String PATH_PROJECTS = "/api/v1/projects";

    /** 空间目录：当前主体为 ACTIVE 成员的空间清单（新建项目/空间筛选使用）。 */
    public static final String PATH_WORKSPACES = "/api/v1/workspaces";

    public static final String PATH_PROJECT = PATH_PROJECTS + "/{projectId}";

    public static final String PATH_PROJECT_ARCHIVE = PATH_PROJECT + "/archive";

    public static final String PATH_PROJECT_RESTORE = PATH_PROJECT + "/restore";

    public static final String PATH_LINES = "/api/v1/projects/{projectId}/lines";

    public static final String PATH_LINE = PATH_LINES + "/{lineId}";

    public static final String PATH_LINE_ARCHIVE = PATH_LINE + "/archive";

    public static final String PATH_CAPABILITIES = "/api/v1/projects/{projectId}/capabilities";

    public static final String PATH_SNAPSHOT = "/api/v1/projects/{projectId}/lines/{lineId}/snapshot";

    private final ProjectQueryService projectQueryService;

    private final ProjectManagementService projectManagementService;

    @Autowired
    public ProjectController(ProjectQueryService projectQueryService,
            ObjectProvider<ProjectManagementService> projectManagementServiceProvider) {
        this(projectQueryService, projectManagementServiceProvider.getIfAvailable());
    }

    /** 直接构造（测试/兼容只读上下文时 managementService 可为 null）。 */
    public ProjectController(ProjectQueryService projectQueryService,
            ProjectManagementService projectManagementService) {
        this.projectQueryService = projectQueryService;
        this.projectManagementService = projectManagementService;
    }

    /** 兼容只读联调测试的构造（写端点需通过 Spring 注入完整服务）。 */
    public ProjectController(ProjectQueryService projectQueryService) {
        this(projectQueryService, (ProjectManagementService) null);
    }

    /**
     * 当前登录主体可访问的项目列表（无权限项目不出现；默认排除已归档项目）。
     */
    @GetMapping(PATH_PROJECTS)
    public List<ProjectView> listProjects(Authentication authentication) {
        return projectQueryService.listProjects(authentication.getName());
    }

    /**
     * 当前主体的空间目录：ACTIVE 空间成员身份的空间，default 空间排最前。
     * 新建项目的所属空间与项目菜单的空间筛选用。
     */
    @GetMapping(PATH_WORKSPACES)
    public List<WorkspaceView> listWorkspaces(Authentication authentication) {
        return projectQueryService.listWorkspaces(authentication.getName());
    }

    /**
     * 创建项目并原子创建默认协作线 main；同空间 slug 已存在返回 409 PROJECT_CONFLICT。
     */
    @PostMapping(PATH_PROJECTS)
    public ProjectCreatedResponse createProject(@Valid @RequestBody ProjectCreateRequestDto request,
            Authentication authentication) {
        return projectManagementService.createProject(request, authentication.getName());
    }

    /**
     * 修改项目展示名/slug（需 member.manage 或项目 owner）。
     */
    @PatchMapping(PATH_PROJECT)
    public ProjectView updateProject(
            @PathVariable String projectId,
            @Valid @RequestBody ProjectUpdateRequestDto request,
            Authentication authentication) {
        return projectManagementService.updateProject(projectId, request, authentication.getName());
    }

    /**
     * 归档项目：返回归档前统计的同步绑定数与发布任务数。
     */
    @PostMapping(PATH_PROJECT_ARCHIVE)
    public ProjectArchiveResponse archiveProject(
            @PathVariable String projectId, Authentication authentication) {
        return projectManagementService.archiveProject(projectId, authentication.getName());
    }

    @DeleteMapping(PATH_PROJECT)
    public ResponseEntity<Void> deleteProject(@PathVariable String projectId, Authentication authentication) {
        projectManagementService.deleteProject(projectId, authentication.getName());
        return ResponseEntity.noContent().build();
    }

    /**
     * 恢复已归档项目为 ACTIVE。
     */
    @PostMapping(PATH_PROJECT_RESTORE)
    public ProjectView restoreProject(@PathVariable String projectId, Authentication authentication) {
        return projectManagementService.restoreProject(projectId, authentication.getName());
    }

    /**
     * 项目的协作线列表；默认排除已归档协作线，{@code includeArchived=true} 时包含归档线。
     * 空项目返回空列表，由客户端展示空态。
     */
    @GetMapping(PATH_LINES)
    public List<LineView> listLines(
            @PathVariable String projectId,
            @RequestParam(name = "includeArchived", required = false, defaultValue = "false") boolean includeArchived,
            Authentication authentication) {
        if (includeArchived) {
            return projectQueryService.listLines(projectId, authentication.getName(), true);
        }
        return projectQueryService.listLines(projectId, authentication.getName());
    }

    /**
     * 在项目下创建协作线；同项目重名 409 LINE_CONFLICT。
     */
    @PostMapping(PATH_LINES)
    public LineView createLine(
            @PathVariable String projectId,
            @Valid @RequestBody LineNameRequestDto request,
            Authentication authentication) {
        return projectManagementService.createLine(projectId, request, authentication.getName());
    }

    /**
     * 协作线改名；重名 409 LINE_CONFLICT，归档线 409 LINE_ARCHIVED。
     */
    @PatchMapping(PATH_LINE)
    public LineView renameLine(
            @PathVariable String projectId,
            @PathVariable String lineId,
            @Valid @RequestBody LineNameRequestDto request,
            Authentication authentication) {
        return projectManagementService.renameLine(projectId, lineId, request, authentication.getName());
    }

    /**
     * 归档协作线（设置 archived_at）；归档后不允许新写入/快照读取。
     */
    @PostMapping(PATH_LINE_ARCHIVE)
    public LineView archiveLine(
            @PathVariable String projectId,
            @PathVariable String lineId,
            Authentication authentication) {
        return projectManagementService.archiveLine(projectId, lineId, authentication.getName());
    }

    /**
     * 当前主体对项目生效的权限动作；按钮显隐据此派生，写入时服务端仍重新校验。
     */
    @GetMapping(PATH_CAPABILITIES)
    public CapabilitiesResponse capabilities(
            @PathVariable String projectId, Authentication authentication) {
        return projectQueryService.capabilities(projectId, authentication.getName());
    }

    /**
     * 协作线固定版本快照；省略 rev 取最新，支持 offset/limit 分页与 If-None-Match 条件请求。
     *
     * <p>ETag 取根摘要（无分页参数时形如 {@code "<rootHash>"}；带分页参数时追加分页后缀，
     * 避免不同页共享同一 ETag 导致误返回 304）。
     */
    @GetMapping(PATH_SNAPSHOT)
    public ResponseEntity<SnapshotResponse> snapshot(
            @PathVariable String projectId,
            @PathVariable String lineId,
            @RequestParam(name = "rev", required = false) Long rev,
            @RequestParam(name = "offset", required = false) Integer offset,
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestHeader(name = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch,
            Authentication authentication) {
        SnapshotResponse snapshot = (offset == null && limit == null)
                ? projectQueryService.snapshot(projectId, lineId, rev, authentication.getName())
                : projectQueryService.snapshot(projectId, lineId, rev, offset, limit, authentication.getName());
        String etag = buildEtag(snapshot, offset, limit);
        if (matchesIfNoneMatch(ifNoneMatch, etag, snapshot.rootHash())) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).header(HttpHeaders.ETAG, etag).build();
        }
        return ResponseEntity.ok().header(HttpHeaders.ETAG, etag).body(snapshot);
    }

    /** ETag 取根摘要；带分页参数时追加偏移与上限，保证不同页的表示不同。 */
    static String buildEtag(SnapshotResponse snapshot, Integer offset, Integer limit) {
        StringBuilder value = new StringBuilder("\"").append(snapshot.rootHash());
        if (offset != null || limit != null) {
            value.append('-').append(offset == null ? 0 : offset)
                    .append('-').append(limit == null ? "all" : limit);
        }
        return value.append('"').toString();
    }

    /** 解析 If-None-Match：支持逗号分隔列表、通配符 * 与弱校验前缀 W/。 */
    static boolean matchesIfNoneMatch(String ifNoneMatch, String etag, String rootHash) {
        if (ifNoneMatch == null || ifNoneMatch.isBlank()) {
            return false;
        }
        for (String raw : ifNoneMatch.split(",")) {
            String token = raw.trim();
            if (token.isEmpty()) {
                continue;
            }
            if ("*".equals(token)) {
                return true;
            }
            if (token.startsWith("W/") || token.startsWith("w/")) {
                token = token.substring(2).trim();
            }
            if (token.equals(etag) || token.equals("\"" + rootHash + "\"") || token.equals(rootHash)) {
                return true;
            }
        }
        return false;
    }
}
