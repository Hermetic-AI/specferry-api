package io.specferry.apps.server.service.impl;

import io.specferry.apps.server.api.dto.LineNameRequestDto;
import io.specferry.apps.server.api.dto.ProjectCreateRequestDto;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * 项目/协作线管理服务入口校验单元测试：非法输入在访问数据库前即返回字段级 422，
 * 不依赖 MySQL（其余流程由切片测试与集成测试覆盖）。
 */
class ProjectManagementServiceImplTest {

    @SuppressWarnings("unchecked")
    private final ProjectManagementServiceImpl service = new ProjectManagementServiceImpl(
            (ObjectProvider) mock(ObjectProvider.class),
            (ObjectProvider) mock(ObjectProvider.class),
            (ObjectProvider) mock(ObjectProvider.class),
            (ObjectProvider) mock(ObjectProvider.class),
            (ObjectProvider) mock(ObjectProvider.class),
            (ObjectProvider) mock(ObjectProvider.class));

    @Test
    void createProjectRejectsBlankSlug() {
        assertThatThrownBy(() -> service.createProject(new ProjectCreateRequestDto(null, "  ", null), "alice"))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("slug"));
    }

    @Test
    void createProjectRejectsInvalidWorkspaceId() {
        assertThatThrownBy(() -> service.createProject(
                new ProjectCreateRequestDto("not-a-uuid", "order-service", null), "alice"))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("workspaceId"));
    }

    @Test
    void updateProjectRejectsInvalidProjectId() {
        assertThatThrownBy(() -> service.updateProject("bad-id", null, "alice"))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("projectId"));
    }

    @Test
    void renameLineRejectsInvalidLineId() {
        assertThatThrownBy(() -> service.renameLine(ObjectId.newId().value(), "bad-id",
                new LineNameRequestDto("release-1"), "alice"))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("lineId"));
    }

    @Test
    void archiveLineRejectsInvalidLineId() {
        assertThatThrownBy(() -> service.archiveLine(ObjectId.newId().value(), "bad-id", "alice"))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("lineId"));
    }
}
