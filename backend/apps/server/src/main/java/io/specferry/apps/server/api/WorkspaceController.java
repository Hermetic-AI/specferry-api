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
    public record MemberInput(@NotBlank @Size(max = 160) String username,
                              @NotBlank @Pattern(regexp = "admin|developer") String role) {}
    public record RoleInput(@NotBlank @Pattern(regexp = "admin|developer") String role) {}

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
        service.add(auth.getName(), id, body.username().trim(), body.role());
        return Map.of("ok", true);
    }

    @PatchMapping("/{id}/members/{userId}")
    public Map<String, Boolean> change(@PathVariable String id, @PathVariable String userId,
                                      @Valid @RequestBody RoleInput body, Authentication auth) {
        service.change(auth.getName(), id, userId, body.role());
        return Map.of("ok", true);
    }

    @DeleteMapping("/{id}/members/{userId}")
    public Map<String, Boolean> remove(@PathVariable String id, @PathVariable String userId, Authentication auth) {
        service.change(auth.getName(), id, userId, null);
        return Map.of("ok", true);
    }
}
