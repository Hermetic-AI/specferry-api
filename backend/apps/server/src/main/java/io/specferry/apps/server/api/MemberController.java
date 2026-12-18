package io.specferry.apps.server.api;

import io.specferry.apps.server.api.dto.EffectivePermissionsResponse;
import io.specferry.apps.server.api.dto.MemberGrantRequestDto;
import io.specferry.apps.server.api.dto.MemberRemovalResponse;
import io.specferry.apps.server.api.dto.MemberUpdateRequestDto;
import io.specferry.apps.server.api.dto.ProjectMemberView;
import io.specferry.apps.server.service.MemberManagementService;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 项目成员与角色绑定入口（P1-04）。
 *
 * <p>只做 HTTP 形态适配：主体经 {@code Authentication} 传入，权限（{@code member.manage} 或本人）
 * 与绑定变更、最后一个管理员保护、审计与会话撤销都在 service 内完成。
 */
@RestController
public class MemberController {

    public static final String PATH_MEMBERS = "/api/v1/projects/{projectId}/members";

    public static final String PATH_MEMBER = "/api/v1/projects/{projectId}/members/{userId}";

    public static final String PATH_EFFECTIVE_PERMISSIONS =
            "/api/v1/projects/{projectId}/members/{userId}/effective-permissions";

    private final MemberManagementService memberManagementService;

    public MemberController(MemberManagementService memberManagementService) {
        this.memberManagementService = memberManagementService;
    }

    /**
     * 项目成员列表（空间成员 + 生效角色绑定 + 有效权限集合）。
     */
    @GetMapping(PATH_MEMBERS + "/roles")
    public List<MemberManagementService.GrantableRole> listRoles(
            @PathVariable String projectId, Authentication authentication) {
        return memberManagementService.listRoles(projectId, authentication.getName());
    }

    @GetMapping(PATH_MEMBERS)
    public List<ProjectMemberView> listMembers(
            @PathVariable String projectId, Authentication authentication) {
        return memberManagementService.listMembers(projectId, authentication.getName());
    }

    /**
     * 授予/添加项目成员：请求体 {@code {username, roleCode, expiresAt?}}。
     */
    @PostMapping(PATH_MEMBERS)
    public ProjectMemberView grantMember(
            @PathVariable String projectId,
            @Valid @RequestBody MemberGrantRequestDto request,
            Authentication authentication) {
        return memberManagementService.grantMember(projectId, request, authentication.getName());
    }

    /**
     * 调整项目成员角色：请求体 {@code {roleCode, expiresAt?}}。
     */
    @PatchMapping(PATH_MEMBER)
    public ProjectMemberView updateMember(
            @PathVariable String projectId,
            @PathVariable String userId,
            @Valid @RequestBody MemberUpdateRequestDto request,
            Authentication authentication) {
        return memberManagementService.updateMember(projectId, userId, request, authentication.getName());
    }

    /**
     * 移除项目成员：只删除 project 作用域绑定（保留 workspace 成员关系）。
     */
    @DeleteMapping(PATH_MEMBER)
    public MemberRemovalResponse removeMember(
            @PathVariable String projectId,
            @PathVariable String userId,
            Authentication authentication) {
        return memberManagementService.removeMember(projectId, userId, authentication.getName());
    }

    /**
     * 解释成员为何拥有某些权限：返回有效动作列表及来源角色/作用域，可按 action 过滤。
     */
    @GetMapping(PATH_EFFECTIVE_PERMISSIONS)
    public EffectivePermissionsResponse effectivePermissions(
            @PathVariable String projectId,
            @PathVariable String userId,
            @RequestParam(name = "action", required = false) String action,
            Authentication authentication) {
        return memberManagementService.effectivePermissions(projectId, userId, action,
                authentication.getName());
    }
}
