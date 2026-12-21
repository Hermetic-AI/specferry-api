package io.specferry.apps.server.service.impl;

import io.specferry.apps.server.SpecFerryProperties;
import io.specferry.apps.server.api.dto.ImportOpenApiResponse;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.revision.ChangeCommand;
import io.specferry.core.model.revision.ChangeResult;
import io.specferry.core.model.revision.RevisionStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ImportExportServiceImpl} 资源限额单元测试（P1-07）：文档空/超字节上限、解析对象总数与
 * 单对象大小上限在导入与预览入口生效，限额内请求正常进入合并与提交。
 */
class ImportExportServiceImplLimitsTest {

    private static final ObjectId PROJECT_ID = ObjectId.newId();
    private static final ObjectId LINE_ID = ObjectId.newId();
    private static final ObjectId USER_ID = ObjectId.newId();
    private static final String PRINCIPAL = "alice";

    private static final String DOCUMENT = """
            {
              "openapi": "3.0.3",
              "info": {"title": "T", "version": "1.0.0"},
              "paths": {
                "/x": {
                  "get": {
                    "summary": "查询",
                    "responses": {"200": {"description": "ok"}}
                  }
                }
              }
            }
            """;

    private final RevisionStore store = mock(RevisionStore.class);
    private final UserDirectory userDirectory = mock(UserDirectory.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<ProjectAccessGuard> guardProvider = mock(ObjectProvider.class);

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        when(provider.getObject()).thenReturn(value);
        return provider;
    }

    private ImportExportServiceImpl service(SpecFerryProperties.Limits limits) {
        return new ImportExportServiceImpl(provider(store), provider(userDirectory), guardProvider, limits);
    }

    private static byte[] document() {
        return DOCUMENT.getBytes(StandardCharsets.UTF_8);
    }

    @BeforeEach
    void stubActor() {
        when(userDirectory.requireByUsername(PRINCIPAL))
                .thenReturn(new UserDirectory.UserRecord(USER_ID, "Alice", false));
    }

    @Test
    void nullOrEmptyDocumentIsRejected() {
        ImportExportServiceImpl service = service(new SpecFerryProperties.Limits(10_000L, 10, 10_000L, 10, 100));

        assertThatThrownBy(() -> service.importOpenApi(PROJECT_ID.value(), LINE_ID.value(),
                UUID.randomUUID().toString(), null, PRINCIPAL, false))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("document"));
        assertThatThrownBy(() -> service.previewOpenApi(PROJECT_ID.value(), LINE_ID.value(), new byte[0],
                PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("document"));
    }

    @Test
    void documentAboveImportByteLimitIsRejectedForImportAndPreview() {
        byte[] document = document();
        // 文档字节数大于 32 即超限
        ImportExportServiceImpl service = service(new SpecFerryProperties.Limits(32L, 10, 10_000L, 10, 100));

        assertThatThrownBy(() -> service.importOpenApi(PROJECT_ID.value(), LINE_ID.value(),
                UUID.randomUUID().toString(), document, PRINCIPAL, false))
                .isInstanceOfSatisfying(ChangeValidationException.class, ex -> {
                    assertThat(ex.field()).isEqualTo("document");
                    assertThat(ex.getMessage()).contains("32");
                });
        assertThatThrownBy(() -> service.previewOpenApi(PROJECT_ID.value(), LINE_ID.value(), document,
                PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("document"));
    }

    @Test
    void parsedObjectCountAboveSnapshotLimitIsRejected() {
        // 文档解析出 settings + operation 两个对象，上限 1 应拒绝
        ImportExportServiceImpl service = service(new SpecFerryProperties.Limits(10_000L, 10, 10_000L, 1, 100));

        assertThatThrownBy(() -> service.importOpenApi(PROJECT_ID.value(), LINE_ID.value(),
                UUID.randomUUID().toString(), document(), PRINCIPAL, false))
                .isInstanceOfSatisfying(ChangeValidationException.class, ex -> {
                    assertThat(ex.field()).isEqualTo("document");
                    assertThat(ex.getMessage()).contains("对象总数");
                });
        assertThatThrownBy(() -> service.previewOpenApi(PROJECT_ID.value(), LINE_ID.value(), document(),
                PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.getMessage()).contains("对象总数"));
    }

    @Test
    void parsedObjectAboveSizeLimitIsRejected() {
        // 任意对象 payload 序列化后都超过 16 字节
        ImportExportServiceImpl service = service(new SpecFerryProperties.Limits(10_000L, 10, 16L, 100, 100));

        assertThatThrownBy(() -> service.importOpenApi(PROJECT_ID.value(), LINE_ID.value(),
                UUID.randomUUID().toString(), document(), PRINCIPAL, false))
                .isInstanceOfSatisfying(ChangeValidationException.class, ex -> {
                    assertThat(ex.field()).isEqualTo("document");
                    assertThat(ex.getMessage()).contains("单对象上限");
                });
    }

    @Test
    void documentWithinLimitsIsImportedNormally() {
        ImportExportServiceImpl service = service(new SpecFerryProperties.Limits(10_000L, 10, 10_000L, 100, 100));
        when(store.loadAtRevision(PROJECT_ID, LINE_ID, 0L)).thenReturn(List.of());
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.empty());
        when(store.findByIdemKey(eq(PROJECT_ID), eq(LINE_ID), eq(USER_ID), any(UUID.class)))
                .thenReturn(Optional.empty());
        when(store.apply(any(ChangeCommand.class)))
                .thenReturn(new ChangeResult(1L, ObjectDigest.emptyRoot(), false));

        ImportOpenApiResponse response = service.importOpenApi(PROJECT_ID.value(), LINE_ID.value(),
                UUID.randomUUID().toString(), document(), PRINCIPAL, false);

        assertThat(response.rev()).isEqualTo(1L);
        verify(store).apply(any(ChangeCommand.class));
    }
}
