package io.specferry.apps.server.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.apps.server.SpecFerryProperties;
import io.specferry.apps.server.api.dto.ChangeItemDto;
import io.specferry.apps.server.api.dto.ChangeRequestDto;
import io.specferry.apps.server.api.dto.ChangeResponse;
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

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ChangeServiceImpl} 资源限额单元测试（P1-07）：changes 数量上限、单个对象序列化大小上限、
 * 空操作列表拒绝，以及限额内请求正常提交。
 */
class ChangeServiceImplLimitsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PROJECT_ID = ObjectId.newId().value();
    private static final String LINE_ID = ObjectId.newId().value();
    private static final String PRINCIPAL = "alice";
    private static final ObjectId USER_ID = ObjectId.newId();

    private final RevisionStore store = mock(RevisionStore.class);
    private final UserDirectory userDirectory = mock(UserDirectory.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<ProjectAccessGuard> guardProvider = mock(ObjectProvider.class);

    private static SpecFerryProperties.Limits limits(int maxChanges, long maxObjectBytes) {
        return new SpecFerryProperties.Limits(10_000L, maxChanges, maxObjectBytes, 100, 100);
    }

    private ChangeServiceImpl service(SpecFerryProperties.Limits limits) {
        return new ChangeServiceImpl(provider(store), provider(userDirectory), guardProvider, MAPPER, limits);
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        when(provider.getObject()).thenReturn(value);
        return provider;
    }

    @BeforeEach
    void stubActor() {
        when(userDirectory.requireByUsername(PRINCIPAL))
                .thenReturn(new UserDirectory.UserRecord(USER_ID, "Alice", false));
    }

    private static ObjectNode documentObject(String title) {
        ObjectNode object = MAPPER.createObjectNode();
        object.put("irVersion", 1);
        object.put("id", ObjectId.newId().value());
        object.put("kind", "document");
        object.putNull("parentId");
        object.put("orderKey", "0001");
        object.put("title", title);
        return object;
    }

    private static ChangeItemDto upsert(ObjectNode object) {
        return new ChangeItemDto(ChangeItemDto.OP_UPSERT, object, null, null);
    }

    private static ChangeItemDto delete() {
        return new ChangeItemDto(ChangeItemDto.OP_DELETE, null, ObjectId.newId().value(), null);
    }

    @Test
    void emptyChangesListIsRejectedBeforeStoreAccess() {
        ChangeServiceImpl service = service(limits(10, 100_000L));

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, UUID.randomUUID().toString(),
                new ChangeRequestDto(0L, List.of()), PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("changes"));
        verify(store, never()).findByIdemKey(any(), any(), any(), any());
        verify(store, never()).apply(any());
    }

    @Test
    void nullChangesListIsRejected() {
        ChangeServiceImpl service = service(limits(10, 100_000L));

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, UUID.randomUUID().toString(),
                new ChangeRequestDto(0L, null), PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("changes"));
    }

    @Test
    void changesCountAboveLimitIsRejected() {
        ChangeServiceImpl service = service(limits(2, 100_000L));
        ChangeRequestDto request = new ChangeRequestDto(0L, List.of(delete(), delete(), delete()));

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, UUID.randomUUID().toString(), request,
                PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class, ex -> {
                    assertThat(ex.field()).isEqualTo("changes");
                    assertThat(ex.getMessage()).contains("2");
                });
        verify(store, never()).apply(any());
    }

    @Test
    void upsertObjectAboveSizeLimitIsRejected() {
        ChangeServiceImpl service = service(limits(10, 64L));
        ChangeRequestDto request = new ChangeRequestDto(0L,
                List.of(upsert(documentObject("超长标题".repeat(40)))));

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, UUID.randomUUID().toString(), request,
                PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class, ex -> {
                    assertThat(ex.field()).isEqualTo("changes[0].object");
                    assertThat(ex.getMessage()).contains("64");
                });
        verify(store, never()).apply(any());
    }

    @Test
    void upsertWithoutObjectStillReportsObjectValidationError() {
        ChangeServiceImpl service = service(limits(10, 64L));
        ChangeRequestDto request = new ChangeRequestDto(0L,
                List.of(new ChangeItemDto(ChangeItemDto.OP_UPSERT, null, null, null)));

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, UUID.randomUUID().toString(), request,
                PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class, ex -> {
                    assertThat(ex.field()).isEqualTo("changes[0].object");
                    assertThat(ex.getMessage()).contains("JSON 对象");
                });
    }

    @Test
    void requestWithinLimitsIsCommitted() {
        ChangeServiceImpl service = service(limits(10, 100_000L));
        when(store.findByIdemKey(any(), any(), any(), any())).thenReturn(Optional.empty());
        when(store.loadAll(any(), any())).thenReturn(List.of());
        when(store.apply(any(ChangeCommand.class)))
                .thenReturn(new ChangeResult(1L, ObjectDigest.emptyRoot(), false));
        when(store.head(any(), any())).thenReturn(Optional.empty());
        ChangeRequestDto request = new ChangeRequestDto(0L, List.of(upsert(documentObject("正常文档"))));

        ChangeResponse response = service.submit(PROJECT_ID, LINE_ID, UUID.randomUUID().toString(), request,
                PRINCIPAL);

        assertThat(response.rev()).isEqualTo(1L);
        assertThat(response.replay()).isFalse();
        verify(store).apply(any(ChangeCommand.class));
    }
}
