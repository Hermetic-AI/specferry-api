package io.specferry.apps.server.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.specferry.apps.server.auth.AuthAuditRecorder;
import io.specferry.apps.server.auth.AuthenticatedUser;
import io.specferry.apps.server.auth.InstanceAdminGuard;
import io.specferry.apps.server.auth.external.ExternalLoginService;
import io.specferry.apps.server.auth.external.LoginProviderService;
import io.specferry.core.policy.AuthenticationFailed;
import io.specferry.core.policy.Effect;
import io.specferry.core.model.ObjectId;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 登录方式管理入口（docs/25 §4.3）：平台管理员增删改查、启停、能力清单与「测试连接」。
 * 每个处理器先经 {@link InstanceAdminGuard#require} 校验，非平台管理员得到 403 并留下拒绝审计。
 */
@RestController
public class AdminLoginProviderController {

    public static final String PATH_ADMIN_LOGIN_PROVIDERS = "/api/v1/admin/login-providers";
    public static final String PATH_ADMIN_LOGIN_PROVIDER = "/api/v1/admin/login-providers/{id}";
    public static final String PATH_ADMIN_LOGIN_PROVIDER_STATE = "/api/v1/admin/login-providers/{id}/state";
    public static final String PATH_ADMIN_LOGIN_PROVIDER_CAPABILITIES = "/api/v1/admin/login-providers/capabilities";
    public static final String PATH_ADMIN_LOGIN_PROVIDER_TEST = "/api/v1/admin/login-providers/test";

    private final LoginProviderService providers;

    private final ExternalLoginService externalLogins;

    private final InstanceAdminGuard guard;

    private final AuthAuditRecorder auditRecorder;

    public AdminLoginProviderController(LoginProviderService providers, ExternalLoginService externalLogins,
            InstanceAdminGuard guard, AuthAuditRecorder auditRecorder) {
        this.providers = providers;
        this.externalLogins = externalLogins;
        this.guard = guard;
        this.auditRecorder = auditRecorder;
    }

    /** 可用的类型、密码处理方式、令牌放置方式与内容格式；前端据此渲染，不写死选项。 */
    @GetMapping(PATH_ADMIN_LOGIN_PROVIDER_CAPABILITIES)
    public LoginProviderService.Capabilities capabilities(Authentication authentication) {
        requireAdmin(authentication);
        return providers.capabilities();
    }

    /** 列表：不回 secret（只回 secretSet），带绑定账号数与 FILE/PAGE 维护方式。 */
    @GetMapping(PATH_ADMIN_LOGIN_PROVIDERS)
    public List<LoginProviderService.ProviderView> list(Authentication authentication) {
        requireAdmin(authentication);
        return providers.list();
    }

    /** 新建。code 唯一，创建后不可改；含 secret 而主密钥未配置时得到 422 明确提示。 */
    @PostMapping(PATH_ADMIN_LOGIN_PROVIDERS)
    @ResponseStatus(HttpStatus.CREATED)
    public LoginProviderService.ProviderView create(@RequestBody CreateRequest request,
            Authentication authentication) {
        AuthenticatedUser actor = principal(authentication);
        guard.require(actor.userId());
        return providers.create(new LoginProviderService.CreateRequest(request.code(), request.kind(),
                request.displayName(), request.enabled(), request.config(), request.secret(), request.provision()),
                actor.userId());
    }

    /** 修改：不带 secret 表示保持不变；FILE 预置的只能停用/启用（409）。 */
    @PutMapping(PATH_ADMIN_LOGIN_PROVIDER)
    public LoginProviderService.ProviderView update(@PathVariable String id, @RequestBody UpdateRequest request,
            Authentication authentication) {
        AuthenticatedUser actor = principal(authentication);
        guard.require(actor.userId());
        return providers.update(ObjectId.of(id), new LoginProviderService.UpdateRequest(request.kind(),
                request.displayName(), request.enabled(), request.config(), request.secret(), request.provision()),
                actor.userId());
    }

    /** 停用或启用（docs/25 §4.4：停用只影响后续登录，已登录的账号不受影响）。 */
    @PutMapping(PATH_ADMIN_LOGIN_PROVIDER_STATE)
    public Map<String, Boolean> changeState(@PathVariable String id, @RequestBody StateRequest request,
            Authentication authentication) {
        AuthenticatedUser actor = principal(authentication);
        guard.require(actor.userId());
        providers.changeState(ObjectId.of(id), Boolean.TRUE.equals(request.enabled()), actor.userId());
        return Map.of("enabled", Boolean.TRUE.equals(request.enabled()));
    }

    /**
     * 删除：已有账号绑定（identity.provider:&lt;code&gt;）时拒绝（409），只能停用——这些账号没有
     * 本地密码，删掉配置后它们既登不了，也没法重置密码。
     */
    @DeleteMapping(PATH_ADMIN_LOGIN_PROVIDER)
    public Map<String, Boolean> delete(@PathVariable String id, Authentication authentication) {
        AuthenticatedUser actor = principal(authentication);
        guard.require(actor.userId());
        providers.delete(ObjectId.of(id), actor.userId());
        return Map.of("deleted", Boolean.TRUE);
    }

    /**
     * 测试连接（docs/25 §4.4）：用请求体里的配置现场测一次，不落库、不存测试账号、不回令牌；
     * 审计只记结论。
     */
    @PostMapping(PATH_ADMIN_LOGIN_PROVIDER_TEST)
    public ExternalLoginService.TestOutcome test(@RequestBody TestRequest request, Authentication authentication) {
        AuthenticatedUser actor = principal(authentication);
        guard.require(actor.userId());
        ExternalLoginService.TestOutcome outcome = externalLogins.test(request.kind(), request.config(),
                request.secret(), request.username(), request.password());
        // 审计只记结论，不记配置与凭据（docs/25 §4.6）
        auditRecorder.record(null, "login_provider.test",
                outcome.ok() ? Effect.ALLOW : Effect.DENY, "LOGIN_PROVIDER_TESTED", actor.userId(), null, null);
        return outcome;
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

    /** 创建入参：{code, kind, displayName, enabled?, config, secret?, provision}（前后端契约）。 */
    public record CreateRequest(String code, String kind, String displayName, Boolean enabled,
            JsonNode config, String secret, JsonNode provision) {
    }

    /** 修改入参：不带 secret 表示保持不变；code 不接受（创建后不可改）。 */
    public record UpdateRequest(String kind, String displayName, Boolean enabled,
            JsonNode config, String secret, JsonNode provision) {
    }

    /** 启停入参。 */
    public record StateRequest(@NotNull Boolean enabled) {
    }

    /** 测试入参：配置取请求体（不是数据库里的），测试账号与密码只用于这一次请求。 */
    public record TestRequest(@NotBlank String kind, JsonNode config, String secret,
            String username, String password) {
    }
}
