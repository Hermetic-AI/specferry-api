package io.specferry.apps.server.api;

import io.specferry.apps.server.auth.AuthAuditRecorder;
import io.specferry.apps.server.auth.AuthenticatedUser;
import io.specferry.apps.server.auth.InstanceAdminGuard;
import io.specferry.core.policy.AuthenticationFailed;
import io.specferry.apps.server.service.InstanceSettingService;
import io.specferry.core.policy.Effect;
import io.specferry.core.model.ObjectId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 平台级设置（docs/24 §4.3 第一批）：目前只有开放注册开关。
 * 关闭后登录页不显示「注册账号」，{@code POST /auth/register} 直接拒绝。
 */
@RestController
public class AdminSettingController {

    public static final String PATH_ADMIN_SETTINGS = "/api/v1/admin/settings";

    private final InstanceSettingService settings;

    private final InstanceAdminGuard guard;

    private final AuthAuditRecorder auditRecorder;

    public AdminSettingController(InstanceSettingService settings, InstanceAdminGuard guard,
            AuthAuditRecorder auditRecorder) {
        this.settings = settings;
        this.guard = guard;
        this.auditRecorder = auditRecorder;
    }

    @GetMapping(PATH_ADMIN_SETTINGS)
    public Map<String, Object> get(Authentication authentication) {
        guard.require(principal(authentication).userId());
        return Map.of("allowRegister", settings.allowRegister());
    }

    @PutMapping(PATH_ADMIN_SETTINGS)
    public Map<String, Object> put(@Valid @RequestBody SettingsRequest request, Authentication authentication) {
        ObjectId actor = principal(authentication).userId();
        guard.require(actor);
        settings.setAllowRegister(request.allowRegister(), actor);
        // 审计沿用 docs/24 §4.5：setting.update，原因码区分开与关
        auditRecorder.record(null, "setting.update", Effect.ALLOW,
                request.allowRegister() ? "ALLOW_REGISTER_ON" : "ALLOW_REGISTER_OFF", actor, null, null);
        return Map.of("allowRegister", request.allowRegister());
    }

    private static AuthenticatedUser principal(Authentication authentication) {
        if (authentication == null || !(authentication.getPrincipal() instanceof AuthenticatedUser user)) {
            throw new AuthenticationFailed("AUTH_NO_SESSION");
        }
        return user;
    }

    /** 设置入参。 */
    public record SettingsRequest(@NotNull Boolean allowRegister) {
    }
}
