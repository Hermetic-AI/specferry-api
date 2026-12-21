package io.specferry.apps.server.api;

import io.specferry.apps.server.security.SecurityConfig;
import io.specferry.apps.server.service.WorkspaceConflictException;
import io.specferry.apps.server.service.impl.WorkspaceManagementService;
import io.specferry.apps.server.web.TraceIdConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(WorkspaceController.class)
@Import({SecurityConfig.class, TraceIdConfig.class, GlobalExceptionHandler.class})
class WorkspaceApiSliceTest {
    @Autowired private MockMvc mvc;
    @MockitoBean private WorkspaceManagementService service;

    @Test
    void managementRequiresLogin() throws Exception {
        mvc.perform(get("/api/v1/workspaces/management")).andExpect(status().isUnauthorized());
    }

    @Test
    @WithMockUser
    void createReturnsManagedSpace() throws Exception {
        when(service.create("user", "订单", "orders")).thenReturn(
                new WorkspaceManagementService.Space("w", "orders", "订单", "ACTIVE", true));
        mvc.perform(post("/api/v1/workspaces").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"slug":"orders","displayName":" 订单 "}
                        """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.canManage").value(true))
                .andExpect(jsonPath("$.displayName").value("订单"));
    }

    @Test
    @WithMockUser
    void invalidRoleIsRejectedBeforeMutation() throws Exception {
        // docs/24 §4.3 第二批：角色编码合法性移到 service 校验（角色表）；控制器只拦非法长度，
        // 非法请求不得触达 service（变异前拒绝）
        mvc.perform(post("/api/v1/workspaces/w/members").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"username":"member","spaceRole":"%s"}
                        """.formatted("x".repeat(65))))
                .andExpect(status().isUnprocessableEntity());
        verifyNoInteractions(service);
    }

    @Test
    @WithMockUser
    void activeProjectsPreventArchival() throws Exception {
        doThrow(new WorkspaceConflictException("请先归档空间内全部项目"))
                .when(service).transition("user", "w", "ARCHIVED");
        mvc.perform(post("/api/v1/workspaces/w/archive").with(csrf()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("WORKSPACE_CONFLICT"));
    }
}
