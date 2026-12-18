package io.specferry.apps.server.service.impl;

import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.SnapshotTooLargeException;
import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * 项目查询服务快照分页参数校验单元测试：非法分页参数在访问存储前即返回 422/上限错误，
 * 不依赖 MySQL。
 */
class ProjectQueryServiceImplTest {

    private static final String PROJECT_ID = ObjectId.newId().value();
    private static final String LINE_ID = ObjectId.newId().value();

    @SuppressWarnings("unchecked")
    private final ProjectQueryServiceImpl service = new ProjectQueryServiceImpl(
            (ObjectProvider) mock(ObjectProvider.class),
            (ObjectProvider) mock(ObjectProvider.class),
            (ObjectProvider) mock(ObjectProvider.class),
            (ObjectProvider) mock(ObjectProvider.class),
            (ObjectProvider) mock(ObjectProvider.class));

    @Test
    void snapshotRejectsNegativeOffset() {
        assertThatThrownBy(() -> service.snapshot(PROJECT_ID, LINE_ID, null, -1, 10, "alice"))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("offset"));
    }

    @Test
    void snapshotRejectsNonPositiveLimit() {
        assertThatThrownBy(() -> service.snapshot(PROJECT_ID, LINE_ID, null, 0, 0, "alice"))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("limit"));
    }

    @Test
    void snapshotRejectsLimitAboveMaxObjects() {
        assertThatThrownBy(() -> service.snapshot(PROJECT_ID, LINE_ID, null, 0, 10001, "alice"))
                .isInstanceOf(SnapshotTooLargeException.class);
    }
}
