package io.specferry.apps.server.api;

import io.specferry.apps.server.auth.AuthenticatedUser;
import io.specferry.apps.server.auth.InstanceAdminGuard;
import io.specferry.core.policy.AuthenticationFailed;
import io.specferry.apps.server.service.InstanceSettingService;
import io.specferry.apps.server.service.InstanceUserManagementService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 平台管理员入口（docs/24 §4.3 第一批）。每个处理器先经 {@link InstanceAdminGuard#require} 校验，
 * 再进入业务；非平台管理员得到 403 并留下 {@code DENY / PLATFORM_ADMIN_REQUIRED} 审计。
 */
@RestController
public class AdminUserController {

    public static final String PATH_OVERVIEW = "/api/v1/admin/overview";
    public static final String PATH_ADMIN_USERS = "/api/v1/admin/users";
    public static final String PATH_ADMIN_USER = "/api/v1/admin/users/{userId}";
    public static final String PATH_ADMIN_USER_STATE = "/api/v1/admin/users/{userId}/state";
    public static final String PATH_ADMIN_USER_PASSWORD_RESET = "/api/v1/admin/users/{userId}/password-reset";
    public static final String PATH_ADMIN_USER_SESSIONS_REVOKE = "/api/v1/admin/users/{userId}/sessions/revoke";
    public static final String PATH_ADMIN_USER_INSTANCE_ADMIN = "/api/v1/admin/users/{userId}/instance-admin";

    private final InstanceUserManagementService users;

    private final InstanceAdminGuard guard;

    public AdminUserController(InstanceUserManagementService users, InstanceAdminGuard guard) {
        this.users = users;
        this.guard = guard;
    }

    @GetMapping(PATH_OVERVIEW)
    public InstanceUserManagementService.Overview overview(Authentication authentication) {
        requireAdmin(authentication);
        return users.overview();
    }

    @GetMapping(PATH_ADMIN_USERS)
    public InstanceUserManagementService.Page list(
            @RequestParam(name = "query", required = false) String query,
            @RequestParam(name = "state", required = false) String state,
            @RequestParam(name = "instanceAdmin", required = false) Boolean instanceAdmin,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "20") int size,
            Authentication authentication) {
        requireAdmin(authentication);
        return users.list(query, state, instanceAdmin, page, size);
    }

    @PostMapping(PATH_ADMIN_USERS)
    @ResponseStatus(HttpStatus.CREATED)
    public InstanceUserManagementService.CreatedUser create(
            @Valid @RequestBody CreateRequest request, Authentication authentication) {
        return users.create(new InstanceUserManagementService.Create(request.username(), request.displayName(),
                request.contactEmail(), request.password(), request.instanceAdmin(),
                request.workspaceId(), request.spaceRole(), request.projectRole()), principal(authentication).userId());
    }

    @PatchMapping(PATH_ADMIN_USER)
    public InstanceUserManagementService.AdminUserView update(
            @PathVariable String userId, @Valid @RequestBody UpdateRequest request, Authentication authentication) {
        return users.update(io.specferry.core.model.ObjectId.of(userId),
                new InstanceUserManagementService.Update(request.displayName(), request.contactEmail()),
                principal(authentication).userId());
    }

    @PostMapping(PATH_ADMIN_USER_STATE)
    public Map<String, Object> changeState(
            @PathVariable String userId, @Valid @RequestBody StateRequest request, Authentication authentication) {
        users.changeState(io.specferry.core.model.ObjectId.of(userId), request.state(), principal(authentication).userId());
        return Map.of("state", request.state());
    }

    @PostMapping(PATH_ADMIN_USER_PASSWORD_RESET)
    public Map<String, String> resetPassword(@PathVariable String userId, Authentication authentication) {
        String temporary = users.resetPassword(io.specferry.core.model.ObjectId.of(userId),
                principal(authentication).userId());
        return Map.of("temporaryPassword", temporary);
    }

    @PostMapping(PATH_ADMIN_USER_SESSIONS_REVOKE)
    public Map<String, Long> revokeSessions(@PathVariable String userId, Authentication authentication) {
        long revoked = users.revokeSessions(io.specferry.core.model.ObjectId.of(userId),
                principal(authentication).userId());
        return Map.of("revoked", revoked);
    }

    @PutMapping(PATH_ADMIN_USER_INSTANCE_ADMIN)
    public Map<String, Boolean> grantInstanceAdmin(@PathVariable String userId, Authentication authentication) {
        users.grantInstanceAdmin(io.specferry.core.model.ObjectId.of(userId), principal(authentication).userId());
        return Map.of("instanceAdmin", Boolean.TRUE);
    }

    @DeleteMapping(PATH_ADMIN_USER_INSTANCE_ADMIN)
    public Map<String, Boolean> revokeInstanceAdmin(@PathVariable String userId, Authentication authentication) {
        users.revokeInstanceAdmin(io.specferry.core.model.ObjectId.of(userId), principal(authentication).userId());
        return Map.of("instanceAdmin", Boolean.FALSE);
    }

    private void requireAdmin(Authentication authentication) {
        guard.require(principal(authentication).userId());
    }

    private static AuthenticatedUser principal(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof AuthenticatedUser user)) {
            throw new AuthenticationFailed("AUTH_NO_SESSION");
        }
        return user;
    }

    /** 新建账号入参（docs/24 §4.3）。password 缺省时服务端生成临时密码；workspaceId + 两角色字段可选。 */
    public record CreateRequest(
            @NotBlank @Size(max = 48) String username,
            @Size(max = 64) String displayName,
            @Size(max = 254) String contactEmail,
            @Size(max = 128) String password,
            Boolean instanceAdmin,
            String workspaceId,
            @Size(max = 64) String spaceRole,
            @Size(max = 64) String projectRole) {
    }

    /** 修改资料入参。 */
    public record UpdateRequest(
            @Size(max = 64) String displayName,
            @Size(max = 254) String contactEmail) {
    }

    /** 停用/启用人参。 */
    public record StateRequest(@NotBlank String state) {
    }
}
