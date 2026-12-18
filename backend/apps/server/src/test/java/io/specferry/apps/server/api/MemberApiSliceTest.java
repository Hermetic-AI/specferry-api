package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.EffectivePermissionsResponse;
import io.specferry.apps.server.api.dto.MemberGrantRequestDto;
import io.specferry.apps.server.api.dto.MemberRemovalResponse;
import io.specferry.apps.server.api.dto.MemberRoleAssignment;
import io.specferry.apps.server.api.dto.MemberUpdateRequestDto;
import io.specferry.apps.server.api.dto.PermissionGrant;
import io.specferry.apps.server.api.dto.ProjectMemberView;
import io.specferry.apps.server.security.SecurityConfig;
import io.specferry.apps.server.service.LastAdminProtectedException;
import io.specferry.apps.server.service.MemberManagementService;
import io.specferry.apps.server.service.MemberNotFoundException;
import io.specferry.apps.server.web.TraceIdConfig;
import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 项目成员管理入口 HTTP 契约（P1-04）：认证、成员列表、授予/调整/移除、有效权限解释、
 * 最后一个管理员保护 409、成员不存在 404 与参数校验 422。service 层 mock，不依赖数据库。
 */
@WebMvcTest(MemberController.class)
@Import({SecurityConfig.class, TraceIdConfig.class, GlobalExceptionHandler.class})
class MemberApiSliceTest {

    private static final String PROJECT_ID = ObjectId.newId().value();
    private static final String USER_ID = ObjectId.newId().value();

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private MemberManagementService memberManagementService;

    @Test
    void unauthenticatedListMembersIsRejected() throws Exception {
        mvc.perform(get(MemberController.PATH_MEMBERS, PROJECT_ID))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(ApiError.UNAUTHENTICATED));
    }

    @Test
    @WithMockUser
    void listMembersReturnsRolesAndPermissions() throws Exception {
        when(memberManagementService.listMembers(eq(PROJECT_ID), eq("user"))).thenReturn(List.of(
                new ProjectMemberView(USER_ID, "alice", "Alice", "ACTIVE",
                        List.of(new MemberRoleAssignment("developer", "project", PROJECT_ID, null)),
                        List.of("contract.read", "contract.write"))));

        mvc.perform(get(MemberController.PATH_MEMBERS, PROJECT_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].userId").value(USER_ID))
                .andExpect(jsonPath("$[0].username").value("alice"))
                .andExpect(jsonPath("$[0].displayName").value("Alice"))
                .andExpect(jsonPath("$[0].state").value("ACTIVE"))
                .andExpect(jsonPath("$[0].roles[0].roleCode").value("developer"))
                .andExpect(jsonPath("$[0].roles[0].scope").value("project"))
                .andExpect(jsonPath("$[0].permissions[0]").value("contract.read"));
    }

    @Test
    @WithMockUser
    void grantMemberDelegatesAndReturnsMemberView() throws Exception {
        when(memberManagementService.grantMember(eq(PROJECT_ID), any(MemberGrantRequestDto.class), eq("user")))
                .thenReturn(new ProjectMemberView(USER_ID, "alice", "Alice", "ACTIVE",
                        List.of(new MemberRoleAssignment("developer", "project", PROJECT_ID, null)),
                        List.of("contract.read")));

        mvc.perform(post(MemberController.PATH_MEMBERS, PROJECT_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"roleCode\":\"developer\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(USER_ID))
                .andExpect(jsonPath("$.roles[0].roleCode").value("developer"));
    }

    @Test
    @WithMockUser
    void grantMemberMissingRoleCodeIs422() throws Exception {
        mvc.perform(post(MemberController.PATH_MEMBERS, PROJECT_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value(ApiError.VALIDATION_FAILED))
                .andExpect(jsonPath("$.errors[0].field").value("roleCode"));
    }

    @Test
    @WithMockUser
    void updateMemberDelegatesAndReturnsMemberView() throws Exception {
        when(memberManagementService.updateMember(eq(PROJECT_ID), eq(USER_ID), any(MemberUpdateRequestDto.class),
                eq("user"))).thenReturn(new ProjectMemberView(USER_ID, "alice", "Alice", "ACTIVE",
                        List.of(new MemberRoleAssignment("admin", "project", PROJECT_ID, null)),
                        List.of("member.manage")));

        mvc.perform(patch(MemberController.PATH_MEMBER, PROJECT_ID, USER_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleCode\":\"admin\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles[0].roleCode").value("admin"))
                .andExpect(jsonPath("$.permissions[0]").value("member.manage"));
    }

    @Test
    @WithMockUser
    void downgradingLastAdminIs409() throws Exception {
        when(memberManagementService.updateMember(eq(PROJECT_ID), eq(USER_ID), any(MemberUpdateRequestDto.class),
                eq("user"))).thenThrow(new LastAdminProtectedException("不能移除或降级项目/空间最后一个拥有管理权限的成员"));

        mvc.perform(patch(MemberController.PATH_MEMBER, PROJECT_ID, USER_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleCode\":\"developer\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(ApiError.LAST_ADMIN_PROTECTED));
    }

    @Test
    @WithMockUser
    void removeMemberReturnsRemovedFlag() throws Exception {
        when(memberManagementService.removeMember(eq(PROJECT_ID), eq(USER_ID), eq("user")))
                .thenReturn(new MemberRemovalResponse(PROJECT_ID, USER_ID, true));

        mvc.perform(delete(MemberController.PATH_MEMBER, PROJECT_ID, USER_ID).with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.projectId").value(PROJECT_ID))
                .andExpect(jsonPath("$.userId").value(USER_ID))
                .andExpect(jsonPath("$.removed").value(true));
    }

    @Test
    @WithMockUser
    void removeMissingMemberIs404() throws Exception {
        when(memberManagementService.removeMember(eq(PROJECT_ID), eq(USER_ID), eq("user")))
                .thenThrow(new MemberNotFoundException("成员不存在"));

        mvc.perform(delete(MemberController.PATH_MEMBER, PROJECT_ID, USER_ID).with(csrf()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(ApiError.NOT_FOUND));
    }

    @Test
    @WithMockUser
    void effectivePermissionsReturnsGrantsAndForwardsActionFilter() throws Exception {
        when(memberManagementService.effectivePermissions(eq(PROJECT_ID), eq(USER_ID), eq("docs.publish"),
                eq("user"))).thenReturn(new EffectivePermissionsResponse(PROJECT_ID, USER_ID, "alice", "Alice",
                        "ACTIVE", List.of("docs.publish"),
                        List.of(new PermissionGrant("docs.publish", "admin", ObjectId.newId().value(),
                                "workspace", ObjectId.newId().value(), null))));

        mvc.perform(get(MemberController.PATH_EFFECTIVE_PERMISSIONS, PROJECT_ID, USER_ID)
                        .param("action", "docs.publish"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.projectId").value(PROJECT_ID))
                .andExpect(jsonPath("$.userId").value(USER_ID))
                .andExpect(jsonPath("$.actions[0]").value("docs.publish"))
                .andExpect(jsonPath("$.grants[0].roleCode").value("admin"))
                .andExpect(jsonPath("$.grants[0].scopeType").value("workspace"));
    }
}
