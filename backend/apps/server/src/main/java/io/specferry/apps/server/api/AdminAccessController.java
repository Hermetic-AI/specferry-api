package io.specferry.apps.server.api;

import io.specferry.apps.server.auth.AuthenticatedUser;
import io.specferry.apps.server.auth.InstanceAdminGuard;
import io.specferry.apps.server.service.InstancePermissions;
import io.specferry.apps.server.service.impl.InstanceAccessService;
import io.specferry.core.model.ObjectId;
import io.specferry.core.policy.AuthenticationFailed;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 三层权限清单与账号访问概览（docs/24 §4.3 第二批，要求平台管理员）。
 * 权限同时返回编码和中文名，前端只显示中文名（docs/24 §2）。
 */
@RestController
public class AdminAccessController {

    public static final String PATH_ADMIN_PERMISSIONS = "/api/v1/admin/permissions";
    public static final String PATH_ADMIN_ACCESS = "/api/v1/admin/users/{userId}/access";
    public static final String PATH_ADMIN_ACCESS_CHECK = "/api/v1/admin/access/check";

    private final InstanceAdminGuard guard;

    private final InstanceAccessService access;

    public AdminAccessController(InstanceAdminGuard guard, InstanceAccessService access) {
        this.guard = guard;
        this.access = access;
    }

    @GetMapping(PATH_ADMIN_PERMISSIONS)
    public Map<String, Object> permissions(Authentication authentication) {
        guard.require(principal(authentication).userId());
        return Map.of("platform", InstancePermissions.PLATFORM,
                "space", InstancePermissions.space(),
                "project", InstancePermissions.project());
    }

    @GetMapping(PATH_ADMIN_ACCESS)
    public InstanceAccessService.AccessView userAccess(@PathVariable String userId, Authentication authentication) {
        guard.require(principal(authentication).userId());
        return access.access(ObjectId.of(userId));
    }

    @GetMapping(PATH_ADMIN_ACCESS_CHECK)
    public InstanceAccessService.CheckView check(
            @RequestParam("userId") String userId,
            @RequestParam("projectId") String projectId,
            Authentication authentication) {
        guard.require(principal(authentication).userId());
        return access.check(ObjectId.of(userId), ObjectId.of(projectId));
    }

    private static AuthenticatedUser principal(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof AuthenticatedUser user)) {
            throw new AuthenticationFailed("AUTH_NO_SESSION");
        }
        return user;
    }
}
