package io.specferry.apps.server.api;

import io.specferry.apps.server.service.impl.WorkspaceManagementService;
import io.specferry.apps.server.service.impl.WorkspaceManagementService.Member;
import io.specferry.apps.server.service.impl.WorkspaceManagementService.Project;
import io.specferry.apps.server.service.impl.WorkspaceManagementService.Space;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/workspaces")
public class WorkspaceController {
    private final WorkspaceManagementService service;

    public WorkspaceController(WorkspaceManagementService service) {
        this.service = service;
    }

    public record SpaceInput(@NotBlank @Size(max = 255) String displayName,
                             @NotBlank @Pattern(regexp = "[a-z0-9][a-z0-9_-]{0,159}") String slug) {}
    /** docs/24 §4.3 第二批：入参拆成两个角色字段。spaceRole 不传即空间成员；projectRole 不传即不授予。 */
    public record MemberInput(@NotBlank @Size(max = 160) String username,
                              @Size(max = 64) String spaceRole,
                              @Size(max = 64) String projectRole) {}
    public record RoleInput(@Size(max = 64) String spaceRole,
                            @Size(max = 64) String projectRole) {}

    @GetMapping("/management")
    public List<Space> management(Authentication auth) {
        return service.list(auth.getName());
    }

    @PostMapping
    public Space create(@Valid @RequestBody SpaceInput body, Authentication auth) {
        return service.create(auth.getName(), body.displayName().trim(), body.slug());
    }

    @PatchMapping("/{id}")
    public Space edit(@PathVariable String id, @Valid @RequestBody SpaceInput body, Authentication auth) {
        return service.edit(auth.getName(), id, body.displayName().trim(), body.slug());
    }

    @PostMapping("/{id}/archive")
    public Map<String, Boolean> archive(@PathVariable String id, Authentication auth) {
        service.transition(auth.getName(), id, "ARCHIVED");
        return Map.of("ok", true);
    }

    @PostMapping("/{id}/restore")
    public Map<String, Boolean> restore(@PathVariable String id, Authentication auth) {
        service.transition(auth.getName(), id, "ACTIVE");
        return Map.of("ok", true);
    }

    @DeleteMapping("/{id}")
    public Map<String, Boolean> delete(@PathVariable String id, Authentication auth) {
        service.transition(auth.getName(), id, "DELETED");
        return Map.of("ok", true);
    }

    @GetMapping("/{id}/projects")
    public List<Project> projects(@PathVariable String id, Authentication auth) {
        return service.projects(auth.getName(), id);
    }

    @GetMapping("/{id}/members")
    public List<Member> members(@PathVariable String id, Authentication auth) {
        return service.members(auth.getName(), id);
    }

    @PostMapping("/{id}/members")
    public Map<String, Boolean> add(@PathVariable String id, @Valid @RequestBody MemberInput body, Authentication auth) {
        service.add(auth.getName(), id, body.username().trim(), body.spaceRole(), body.projectRole());
        return Map.of("ok", true);
    }

    @PatchMapping("/{id}/members/{userId}")
    public Map<String, Boolean> change(@PathVariable String id, @PathVariable String userId,
                                      @Valid @RequestBody RoleInput body, Authentication auth) {
        service.change(auth.getName(), id, userId, body.spaceRole(), body.projectRole());
        return Map.of("ok", true);
    }

    @DeleteMapping("/{id}/members/{userId}")
    public Map<String, Boolean> remove(@PathVariable String id, @PathVariable String userId, Authentication auth) {
        service.remove(auth.getName(), id, userId);
        return Map.of("ok", true);
    }

    /** 角色清单（docs/24 §4.3 第二批）。kind = SPACE 或 PROJECT；projectId 过滤出可用在该项目的角色。 */
    @GetMapping("/{id}/roles")
    public List<WorkspaceManagementService.RoleView> roles(@PathVariable String id,
            @RequestParam(name = "kind", required = false) String kind,
            @RequestParam(name = "projectId", required = false) String projectId, Authentication auth) {
        return service.roles(auth.getName(), id, kind, projectId);
    }

    @PostMapping("/{id}/roles")
    public WorkspaceManagementService.RoleView createRole(@PathVariable String id,
            @Valid @RequestBody RoleBody body, Authentication auth) {
        return service.createRole(auth.getName(), id, body.toInput());
    }

    @PutMapping("/{id}/roles/{roleId}")
    public WorkspaceManagementService.RoleView updateRole(@PathVariable String id, @PathVariable String roleId,
            @Valid @RequestBody RoleBody body, Authentication auth) {
        return service.updateRole(auth.getName(), id, roleId, body.toInput());
    }

    @DeleteMapping("/{id}/roles/{roleId}")
    public Map<String, Boolean> deleteRole(@PathVariable String id, @PathVariable String roleId, Authentication auth) {
        service.deleteRole(auth.getName(), id, roleId);
        return Map.of("ok", true);
    }

    /** 角色入参。kind = SPACE / PROJECT；projectId 非空 = 只属于该项目的专属角色。 */
    public record RoleBody(String code, String kind, String displayName, String description, String projectId,
                           List<String> actions) {
        WorkspaceManagementService.RoleInput toInput() {
            return new WorkspaceManagementService.RoleInput(code, kind, displayName, description, projectId, actions);
        }
    }
}
