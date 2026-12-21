package io.specferry.apps.server.api;

import io.specferry.apps.server.auth.BootstrapService;
import io.specferry.apps.server.api.dto.ProjectCreateRequestDto;
import io.specferry.apps.server.service.ProjectConflictException;
import io.specferry.apps.server.service.impl.WorkspaceManagementService;
import org.springframework.security.access.AccessDeniedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named="SF_FRESH_MYSQL_URL", matches=".+")
@SpringBootTest(properties = {
    "spring.datasource.url=${SF_FRESH_MYSQL_URL}",
    "spring.datasource.username=${SF_IT_MYSQL_USER}",
    "spring.datasource.password=${SF_IT_MYSQL_PASSWORD}",
    "SPECFERRY_ADMIN_PASSWORD=initial-test-only"
})
@AutoConfigureMockMvc
class DefaultAdminTest {
    @Autowired BootstrapService administrators;
    @Autowired MockMvc mvc;

    @Autowired io.specferry.apps.server.service.ProjectManagementService projects;
    @Autowired io.specferry.apps.server.service.ProjectQueryService directory;

    @Test
    void registerLoginAndCreateInPersonalSpace() throws Exception {
        String body = "{\"username\":\"test.member\",\"password\":\"abc\"}";
        mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(body.replace("abc", "ab"))).andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(body)).andExpect(status().isCreated());
        mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(body)).andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(body)).andExpect(status().isOk()).andExpect(jsonPath("$.username").value("test.member"));
        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(body)).andExpect(status().isOk());
        var spaces = directory.listWorkspaces("test.member");
        assertThat(spaces).hasSize(1);
        assertThat(spaces.get(0).displayName()).isEqualTo("个人空间");
        var project = projects.createProject(new io.specferry.apps.server.api.dto.ProjectCreateRequestDto(
                null, "first-project", "首个项目"), "test.member");
        assertThat(project.workspaceId()).isEqualTo(spaces.get(0).workspaceId());
    }

    @Autowired WorkspaceManagementService workspaces;

    @Test
    void onlyManagersCanWriteAndDeletedProjectsCannotBeRestored() throws Exception {
        String developer = "test.developer";
        mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"username":"test.developer","password":"test-only"}
                        """)).andExpect(status().isCreated());
        String workspace = workspaces.create("admin", "研发", "engineering").workspaceId();
        workspaces.add("admin", workspace, developer, null, "developer");
        var request = new ProjectCreateRequestDto(workspace, "catalog", "目录");
        assertThat(directory.listWorkspaces(developer)).singleElement()
                .matches(view -> !view.canCreateProject());
        assertThatThrownBy(() -> workspaces.create(developer, "越权", "other"))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> projects.createProject(request, developer))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> projects.createProject(new ProjectCreateRequestDto(null, "try", null), developer))
                .isInstanceOf(AccessDeniedException.class);

        String id = projects.createProject(request, "admin").projectId();
        assertThat(workspaces.projects(developer, workspace)).singleElement()
                .matches(view -> view.canRead() && !view.canManage());
        assertThatThrownBy(() -> projects.archiveProject(id, developer)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> projects.deleteProject(id, "admin")).isInstanceOf(ProjectConflictException.class);
        projects.archiveProject(id, "admin");
        assertThatThrownBy(() -> projects.deleteProject(id, developer)).isInstanceOf(AccessDeniedException.class);
        projects.deleteProject(id, "admin");
        assertThatThrownBy(() -> projects.restoreProject(id, "admin")).isInstanceOf(AccessDeniedException.class);
        assertThat(workspaces.projects("admin", workspace)).isEmpty();
        workspaces.transition("admin", workspace, "ARCHIVED");
        workspaces.transition("admin", workspace, "DELETED");
    }

    @Test
    void firstLoginWorksAndExistingPasswordIsPreserved() throws Exception {
        assertThat(administrators.hasInstanceAdmin()).isTrue();
        assertThat(administrators.createDefaultAdmin("changed")).isFalse();
        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"admin\",\"password\":\"initial-test-only\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.username").value("admin"));
    }
}
