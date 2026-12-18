package io.specferry.apps.server.api;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.specferry.apps.server.api.dto.CapabilitiesResponse;
import io.specferry.apps.server.api.dto.LineNameRequestDto;
import io.specferry.apps.server.api.dto.LineView;
import io.specferry.apps.server.api.dto.ProjectArchiveResponse;
import io.specferry.apps.server.api.dto.ProjectCreateRequestDto;
import io.specferry.apps.server.api.dto.ProjectCreatedResponse;
import io.specferry.apps.server.api.dto.ProjectView;
import io.specferry.apps.server.api.dto.SnapshotObject;
import io.specferry.apps.server.api.dto.SnapshotResponse;
import io.specferry.apps.server.api.dto.WorkspaceView;
import io.specferry.apps.server.security.SecurityConfig;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.LineConflictException;
import io.specferry.apps.server.service.ProjectArchivedException;
import io.specferry.apps.server.service.ProjectConflictException;
import io.specferry.apps.server.service.ProjectManagementService;
import io.specferry.apps.server.service.ProjectQueryService;
import io.specferry.apps.server.service.SnapshotTooLargeException;
import io.specferry.apps.server.web.TraceIdConfig;
import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 项目与协作线入口 HTTP 契约：只读查询（认证、固定快照形状、校验错误映射）、P1-03 生命周期
 * （创建/归档/协作线冲突）、P2-07 快照分页与 ETag 条件请求（304 空体）。service 层 mock，不依赖数据库。
 */
@WebMvcTest(ProjectController.class)
@Import({SecurityConfig.class, TraceIdConfig.class, GlobalExceptionHandler.class})
class ProjectApiSliceTest {

    private static final String PROJECT_ID = ObjectId.newId().value();
    private static final String WORKSPACE_ID = ObjectId.newId().value();
    private static final String LINE_ID = ObjectId.newId().value();
    private static final String ROOT_HASH = "ab".repeat(32);
    private static final String DIGEST = "cd".repeat(32);

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private ProjectQueryService projectQueryService;

    @MockitoBean
    private ProjectManagementService projectManagementService;

    @Test
    void unauthenticatedListProjectsIsRejected() throws Exception {
        mvc.perform(get(ProjectController.PATH_PROJECTS))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED));
    }

    @Test
    @WithMockUser
    void listProjectsReturnsAccessibleProjects() throws Exception {
        when(projectQueryService.listProjects("user")).thenReturn(List.of(
                new ProjectView(PROJECT_ID, WORKSPACE_ID, "order-service", "order-service")));

        mvc.perform(get(ProjectController.PATH_PROJECTS))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].projectId").value(PROJECT_ID))
                .andExpect(jsonPath("$[0].slug").value("order-service"));
    }

    @Test
    void unauthenticatedListWorkspacesIsRejected() throws Exception {
        mvc.perform(get(ProjectController.PATH_WORKSPACES))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED));
    }

    @Test
    @WithMockUser
    void listWorkspacesReturnsActiveWorkspaces() throws Exception {
        when(projectQueryService.listWorkspaces("user")).thenReturn(List.of(
                new WorkspaceView(WORKSPACE_ID, "default", "default", true, true)));

        mvc.perform(get(ProjectController.PATH_WORKSPACES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].workspaceId").value(WORKSPACE_ID))
                .andExpect(jsonPath("$[0].slug").value("default"))
                .andExpect(jsonPath("$[0].displayName").value("default"))
                .andExpect(jsonPath("$[0].isDefault").value(true))
                .andExpect(jsonPath("$[0].canCreateProject").value(true));
    }

    @Test
    @WithMockUser
    void listWorkspacesReturnsEmptyListForNoMembership() throws Exception {
        when(projectQueryService.listWorkspaces("user")).thenReturn(List.of());

        mvc.perform(get(ProjectController.PATH_WORKSPACES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$").isEmpty());
    }

    @Test
    @WithMockUser
    void linesReturnEmptyListForEmptyProject() throws Exception {
        when(projectQueryService.listLines(eq(PROJECT_ID), eq("user"))).thenReturn(List.of());

        mvc.perform(get(ProjectController.PATH_LINES, PROJECT_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$").isEmpty());
    }

    @Test
    @WithMockUser
    void linesReturnLineHead() throws Exception {
        when(projectQueryService.listLines(eq(PROJECT_ID), eq("user"))).thenReturn(List.of(
                new LineView(LINE_ID, "main", 3L, ROOT_HASH)));

        mvc.perform(get(ProjectController.PATH_LINES, PROJECT_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].lineId").value(LINE_ID))
                .andExpect(jsonPath("$[0].rev").value(3))
                .andExpect(jsonPath("$[0].rootHash").value(ROOT_HASH));
    }

    @Test
    @WithMockUser
    void listLinesIncludeArchivedDelegatesToOverload() throws Exception {
        when(projectQueryService.listLines(eq(PROJECT_ID), eq("user"), eq(true))).thenReturn(List.of(
                new LineView(LINE_ID, "main", 1L, ROOT_HASH)));

        mvc.perform(get(ProjectController.PATH_LINES, PROJECT_ID).param("includeArchived", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].lineId").value(LINE_ID));
    }

    @Test
    @WithMockUser
    void archivedProjectLinesMapTo409() throws Exception {
        when(projectQueryService.listLines(eq(PROJECT_ID), eq("user")))
                .thenThrow(new ProjectArchivedException("项目已归档"));

        mvc.perform(get(ProjectController.PATH_LINES, PROJECT_ID))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.PROJECT_ARCHIVED));
    }

    @Test
    @WithMockUser
    void capabilitiesReturnEffectiveActions() throws Exception {
        when(projectQueryService.capabilities(eq(PROJECT_ID), eq("user")))
                .thenReturn(new CapabilitiesResponse(PROJECT_ID, List.of("contract.read", "docs.publish")));

        mvc.perform(get(ProjectController.PATH_CAPABILITIES, PROJECT_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.projectId").value(PROJECT_ID))
                .andExpect(jsonPath("$.actions[0]").value("contract.read"))
                .andExpect(jsonPath("$.actions[1]").value("docs.publish"));
    }

    @Test
    @WithMockUser
    void createProjectReturnsCreatedProjectAndMainLine() throws Exception {
        when(projectManagementService.createProject(any(ProjectCreateRequestDto.class), eq("user")))
                .thenReturn(new ProjectCreatedResponse(PROJECT_ID, WORKSPACE_ID, "order-service", "订单服务",
                        "ACTIVE", LINE_ID, "main", 0L, ROOT_HASH));

        mvc.perform(post(ProjectController.PATH_PROJECTS)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"order-service\",\"displayName\":\"订单服务\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.projectId").value(PROJECT_ID))
                .andExpect(jsonPath("$.workspaceId").value(WORKSPACE_ID))
                .andExpect(jsonPath("$.slug").value("order-service"))
                .andExpect(jsonPath("$.displayName").value("订单服务"))
                .andExpect(jsonPath("$.defaultLineId").value(LINE_ID))
                .andExpect(jsonPath("$.defaultLineName").value("main"))
                .andExpect(jsonPath("$.rev").value(0))
                .andExpect(jsonPath("$.rootHash").value(ROOT_HASH));
    }

    @Test
    @WithMockUser
    void duplicateSlugMapsTo409ProjectConflict() throws Exception {
        when(projectManagementService.createProject(any(ProjectCreateRequestDto.class), eq("user")))
                .thenThrow(new ProjectConflictException("项目 slug 已存在: order-service"));

        mvc.perform(post(ProjectController.PATH_PROJECTS)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"order-service\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.PROJECT_CONFLICT));
    }

    @Test
    @WithMockUser
    void updateProjectReturnsUpdatedView() throws Exception {
        when(projectManagementService.updateProject(eq(PROJECT_ID), any(), eq("user")))
                .thenReturn(new ProjectView(PROJECT_ID, WORKSPACE_ID, "order-v2", "订单服务 V2"));

        mvc.perform(patch(ProjectController.PATH_PROJECT, PROJECT_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"slug\":\"order-v2\",\"displayName\":\"订单服务 V2\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.slug").value("order-v2"))
                .andExpect(jsonPath("$.displayName").value("订单服务 V2"));
    }

    @Test
    @WithMockUser
    void archiveProjectReturnsCounts() throws Exception {
        Instant archivedAt = Instant.parse("2026-12-17T00:00:00Z");
        when(projectManagementService.archiveProject(eq(PROJECT_ID), eq("user")))
                .thenReturn(new ProjectArchiveResponse(PROJECT_ID, "ARCHIVED", archivedAt, 2L, 3L));

        mvc.perform(post(ProjectController.PATH_PROJECT_ARCHIVE, PROJECT_ID).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("ARCHIVED"))
                .andExpect(jsonPath("$.syncBindingCount").value(2))
                .andExpect(jsonPath("$.releaseCount").value(3));
    }

    @Test
    @WithMockUser
    void createLineConflictMapsTo409() throws Exception {
        when(projectManagementService.createLine(eq(PROJECT_ID), any(LineNameRequestDto.class), eq("user")))
                .thenThrow(new LineConflictException("协作线名称已存在: main"));

        mvc.perform(post(ProjectController.PATH_LINES, PROJECT_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"main\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.LINE_CONFLICT));
    }

    @Test
    @WithMockUser
    void createLineReturnsLineView() throws Exception {
        when(projectManagementService.createLine(eq(PROJECT_ID), any(LineNameRequestDto.class), eq("user")))
                .thenReturn(new LineView(LINE_ID, "release-1", 0L, ROOT_HASH));

        mvc.perform(post(ProjectController.PATH_LINES, PROJECT_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"release-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lineId").value(LINE_ID))
                .andExpect(jsonPath("$.name").value("release-1"))
                .andExpect(jsonPath("$.rev").value(0));
    }

    @Test
    @WithMockUser
    void snapshotReturnsFlatObjectWithDigest() throws Exception {
        var object = JsonNodeFactory.instance.objectNode();
        object.put("irVersion", 1);
        object.put("id", ObjectId.newId().value());
        object.put("kind", "operation");
        object.putNull("parentId");
        object.put("orderKey", "a100");
        when(projectQueryService.snapshot(eq(PROJECT_ID), eq(LINE_ID), eq(2L), eq("user")))
                .thenReturn(new SnapshotResponse(PROJECT_ID, LINE_ID, 2L, ROOT_HASH,
                        List.of(new SnapshotObject(DIGEST, object))));

        mvc.perform(get(ProjectController.PATH_SNAPSHOT, PROJECT_ID, LINE_ID).param("rev", "2"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ETAG, "\"" + ROOT_HASH + "\""))
                .andExpect(jsonPath("$.rev").value(2))
                .andExpect(jsonPath("$.rootHash").value(ROOT_HASH))
                .andExpect(jsonPath("$.objects[0].digest").value(DIGEST))
                .andExpect(jsonPath("$.objects[0].object.kind").value("operation"))
                .andExpect(jsonPath("$.objects[0].object.orderKey").value("a100"));
    }

    @Test
    @WithMockUser
    void snapshotIfNoneMatchReturns304WithEmptyBody() throws Exception {
        when(projectQueryService.snapshot(eq(PROJECT_ID), eq(LINE_ID), isNull(), eq("user")))
                .thenReturn(new SnapshotResponse(PROJECT_ID, LINE_ID, 2L, ROOT_HASH, List.of()));

        mvc.perform(get(ProjectController.PATH_SNAPSHOT, PROJECT_ID, LINE_ID))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ETAG, "\"" + ROOT_HASH + "\""));

        mvc.perform(get(ProjectController.PATH_SNAPSHOT, PROJECT_ID, LINE_ID)
                        .header(HttpHeaders.IF_NONE_MATCH, "\"" + ROOT_HASH + "\""))
                .andExpect(status().isNotModified())
                .andExpect(header().string(HttpHeaders.ETAG, "\"" + ROOT_HASH + "\""))
                .andExpect(content().string(""));
    }

    @Test
    @WithMockUser
    void snapshotPaginationDelegatesToOverloadWithPagedEtag() throws Exception {
        var object = JsonNodeFactory.instance.objectNode();
        object.put("irVersion", 1);
        object.put("id", ObjectId.newId().value());
        object.put("kind", "operation");
        object.putNull("parentId");
        object.put("orderKey", "a100");
        when(projectQueryService.snapshot(eq(PROJECT_ID), eq(LINE_ID), eq(2L), eq(1), eq(10), eq("user")))
                .thenReturn(new SnapshotResponse(PROJECT_ID, LINE_ID, 2L, ROOT_HASH,
                        List.of(new SnapshotObject(DIGEST, object))));

        mvc.perform(get(ProjectController.PATH_SNAPSHOT, PROJECT_ID, LINE_ID)
                        .param("rev", "2").param("offset", "1").param("limit", "10"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ETAG, "\"" + ROOT_HASH + "-1-10\""))
                .andExpect(jsonPath("$.objects.length()").value(1))
                .andExpect(jsonPath("$.objects[0].digest").value(DIGEST));
    }

    @Test
    @WithMockUser
    void snapshotTooLargeMapsTo422() throws Exception {
        when(projectQueryService.snapshot(eq(PROJECT_ID), eq(LINE_ID), isNull(), eq("user")))
                .thenThrow(new SnapshotTooLargeException("快照对象数量超过上限 10000"));

        mvc.perform(get(ProjectController.PATH_SNAPSHOT, PROJECT_ID, LINE_ID))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.SNAPSHOT_TOO_LARGE));
    }

    @Test
    @WithMockUser
    void invalidRevMapsTo422WithFieldError() throws Exception {
        when(projectQueryService.snapshot(eq(PROJECT_ID), eq(LINE_ID), eq(99L), eq("user")))
                .thenThrow(new ChangeValidationException("rev", "rev 超出当前水位"));

        mvc.perform(get(ProjectController.PATH_SNAPSHOT, PROJECT_ID, LINE_ID).param("rev", "99"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("rev"));
    }
}
