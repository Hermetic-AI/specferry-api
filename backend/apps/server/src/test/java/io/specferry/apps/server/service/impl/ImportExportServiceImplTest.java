package io.specferry.apps.server.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.apps.server.api.dto.ImportOpenApiResponse;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.ChangeCommand;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.ChangeResult;
import io.specferry.core.model.revision.LineHead;
import io.specferry.core.model.revision.ReplayedChange;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.model.revision.StoredObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * OpenAPI 导入合并语义单元测试（P0-01）：稳定身份复用既有 ID、保留 manual、同文档新键
 * 重导不增版（noop）、preview 不写库、幂等重放返回原根摘要。
 */
class ImportExportServiceImplTest {

    private static final ObjectId PROJECT_ID = ObjectId.newId();
    private static final ObjectId LINE_ID = ObjectId.newId();
    private static final ObjectId USER_ID = ObjectId.newId();
    private static final String PRINCIPAL = "alice";

    private static final String DOCUMENT = """
            {
              "openapi": "3.0.3",
              "info": {"title": "订单服务", "version": "1.0.0"},
              "tags": [{"name": "orders"}],
              "components": {
                "schemas": {
                  "OrderView": {"type": "object", "properties": {"id": {"type": "string"}}}
                }
              },
              "paths": {
                "/orders/{id}": {
                  "get": {
                    "tags": ["orders"],
                    "summary": "查询订单",
                    "responses": {"200": {"description": "订单详情"}}
                  }
                }
              }
            }
            """;

    private final RevisionStore store = mock(RevisionStore.class);
    private final UserDirectory userDirectory = mock(UserDirectory.class);

    @SuppressWarnings("unchecked")
    private final ObjectProvider<ProjectAccessGuard> guardProvider = mock(ObjectProvider.class);

    private final ImportExportServiceImpl service = new ImportExportServiceImpl(
            providerReturning(store), providerReturning(userDirectory), guardProvider);

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> providerReturning(T value) {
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

    private static byte[] document() {
        return DOCUMENT.getBytes(StandardCharsets.UTF_8);
    }

    private void stubEmptyLine() {
        when(store.loadAtRevision(PROJECT_ID, LINE_ID, 0L)).thenReturn(List.of());
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.empty());
        when(store.findByIdemKey(eq(PROJECT_ID), eq(LINE_ID), eq(USER_ID), any(UUID.class)))
                .thenReturn(Optional.empty());
    }

    private static List<StoredObject> storedFrom(ChangeCommand command) {
        return command.ops().stream()
                .filter(ChangeOp.Upsert.class::isInstance)
                .map(ChangeOp.Upsert.class::cast)
                .map(ChangeOp.Upsert::object)
                .map(object -> new StoredObject(object.id(), object.kind(), object.parentId(),
                        object.orderKey(), object.payload()))
                .toList();
    }

    @Test
    void sameDocumentWithNewKeyDoesNotBumpRevisionAndPreservesIds() {
        stubEmptyLine();
        Sha256Digest root1 = Sha256Digest.of("root-1".getBytes(StandardCharsets.UTF_8));
        when(store.apply(any(ChangeCommand.class))).thenReturn(new ChangeResult(1L, root1, false));

        ImportOpenApiResponse first = service.importOpenApi(PROJECT_ID.value(), LINE_ID.value(),
                UUID.randomUUID().toString(), document(), PRINCIPAL, false);
        assertThat(first.rev()).isEqualTo(1L);
        assertThat(first.replay()).isFalse();
        assertThat(first.noop()).isFalse();

        ArgumentCaptor<ChangeCommand> firstCommand = ArgumentCaptor.forClass(ChangeCommand.class);
        verify(store).apply(firstCommand.capture());
        assertThat(firstCommand.getValue().ops()).hasSize(4);
        List<StoredObject> existing = storedFrom(firstCommand.getValue());

        when(store.loadAtRevision(PROJECT_ID, LINE_ID, 1L)).thenReturn(existing);
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.of(new LineHead(1L, root1)));
        when(store.findByIdemKey(eq(PROJECT_ID), eq(LINE_ID), eq(USER_ID), any(UUID.class)))
                .thenReturn(Optional.empty());
        when(store.apply(any(ChangeCommand.class))).thenReturn(new ChangeResult(1L, root1, false));

        ImportOpenApiResponse second = service.importOpenApi(PROJECT_ID.value(), LINE_ID.value(),
                UUID.randomUUID().toString(), document(), PRINCIPAL, false);
        assertThat(second.rev()).isEqualTo(1L);
        assertThat(second.noop()).isTrue();
        assertThat(second.replay()).isFalse();

        ArgumentCaptor<ChangeCommand> secondCommand = ArgumentCaptor.forClass(ChangeCommand.class);
        verify(store, times(2)).apply(secondCommand.capture());
        assertThat(secondCommand.getValue().ops()).isEmpty();

        // preview 复用既有对象时全部 keep，且不写库
        ImportOpenApiResponse.Preview preview = service.previewOpenApi(PROJECT_ID.value(), LINE_ID.value(),
                document(), PRINCIPAL);
        assertThat(preview.baseRev()).isEqualTo(1L);
        assertThat(preview.baseRootHash()).isEqualTo(root1.toHex());
        assertThat(preview.changes()).hasSize(4).allMatch(change -> "keep".equals(change.action()));
        assertThat(preview.conflicts()).isEmpty();
        verify(store, times(2)).apply(any(ChangeCommand.class));
    }

    @Test
    void updateKeepsExistingIdAndManualWhileChangingContract() {
        stubEmptyLine();
        Sha256Digest root1 = Sha256Digest.of("root-1".getBytes(StandardCharsets.UTF_8));
        when(store.apply(any(ChangeCommand.class))).thenReturn(new ChangeResult(1L, root1, false));
        service.importOpenApi(PROJECT_ID.value(), LINE_ID.value(), UUID.randomUUID().toString(),
                document(), PRINCIPAL, false);
        ArgumentCaptor<ChangeCommand> firstCommand = ArgumentCaptor.forClass(ChangeCommand.class);
        verify(store).apply(firstCommand.capture());
        List<StoredObject> existing = storedFrom(firstCommand.getValue());

        // 既有 operation 被人工补写了 manual；候选文档同时修改 responses 与 summary
        StoredObject oldOperation = existing.stream()
                .filter(object -> object.kind() == ObjectKind.OPERATION)
                .findFirst()
                .orElseThrow();
        ObjectNode payloadWithManual = oldOperation.payload().deepCopy();
        payloadWithManual.putObject("manual").put("summary", "人工维护的摘要");
        StoredObject withManual = new StoredObject(oldOperation.id(), oldOperation.kind(),
                oldOperation.parentId(), oldOperation.orderKey(), payloadWithManual);
        List<StoredObject> existingWithManual = existing.stream()
                .map(object -> object.kind() == ObjectKind.OPERATION ? withManual : object)
                .toList();

        when(store.loadAtRevision(PROJECT_ID, LINE_ID, 1L)).thenReturn(existingWithManual);
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.of(new LineHead(1L, root1)));
        when(store.findByIdemKey(eq(PROJECT_ID), eq(LINE_ID), eq(USER_ID), any(UUID.class)))
                .thenReturn(Optional.empty());
        Sha256Digest root2 = Sha256Digest.of("root-2".getBytes(StandardCharsets.UTF_8));
        when(store.apply(any(ChangeCommand.class))).thenReturn(new ChangeResult(2L, root2, false));

        String updated = DOCUMENT.replace("\"订单详情\"", "\"订单详情V2\"")
                .replace("\"查询订单\"", "\"候选摘要\"");
        ImportOpenApiResponse response = service.importOpenApi(PROJECT_ID.value(), LINE_ID.value(),
                UUID.randomUUID().toString(), updated.getBytes(StandardCharsets.UTF_8), PRINCIPAL, false);
        assertThat(response.rev()).isEqualTo(2L);
        assertThat(response.noop()).isFalse();

        ArgumentCaptor<ChangeCommand> secondCommand = ArgumentCaptor.forClass(ChangeCommand.class);
        verify(store, times(2)).apply(secondCommand.capture());
        assertThat(secondCommand.getValue().ops()).hasSize(1);
        IrObject updatedOperation = ((ChangeOp.Upsert) secondCommand.getValue().ops().get(0)).object();
        assertThat(updatedOperation.id()).isEqualTo(oldOperation.id());
        assertThat(updatedOperation.payload().path("manual").path("summary").asText())
                .isEqualTo("人工维护的摘要");
        assertThat(updatedOperation.payload().path("contract").path("responses").path("200")
                .path("description").asText()).isEqualTo("订单详情V2");
    }

    @Test
    void replayReturnsOriginalRootHashAndNoop() {
        byte[] document = document();
        Sha256Digest inputHash = Sha256Digest.of(document);
        Sha256Digest originalRoot = Sha256Digest.of("original".getBytes(StandardCharsets.UTF_8));
        Sha256Digest currentRoot = Sha256Digest.of("current".getBytes(StandardCharsets.UTF_8));
        when(store.findByIdemKey(eq(PROJECT_ID), eq(LINE_ID), eq(USER_ID), any(UUID.class)))
                .thenReturn(Optional.of(new ReplayedChange(1L, inputHash, originalRoot)));
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.of(new LineHead(5L, currentRoot)));

        ImportOpenApiResponse response = service.importOpenApi(PROJECT_ID.value(), LINE_ID.value(),
                UUID.randomUUID().toString(), document, PRINCIPAL, false);

        assertThat(response.rev()).isEqualTo(1L);
        assertThat(response.rootHash()).isEqualTo(originalRoot.toHex());
        assertThat(response.replay()).isTrue();
        assertThat(response.noop()).isTrue();
        verify(store, never()).apply(any());
    }

    @Test
    void previewReportsAmbiguousExistingSettingsAsConflict() {
        ObjectId first = ObjectId.newId();
        ObjectId second = ObjectId.newId();
        ObjectMapper mapper = new ObjectMapper();
        StoredObject settingsA = new StoredObject(first, ObjectKind.SETTINGS, null, "0000",
                mapper.createObjectNode().put("title", "A"));
        StoredObject settingsB = new StoredObject(second, ObjectKind.SETTINGS, null, "0001",
                mapper.createObjectNode().put("title", "B"));
        when(store.loadAtRevision(PROJECT_ID, LINE_ID, 2L)).thenReturn(List.of(settingsA, settingsB));
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.of(new LineHead(2L, ObjectDigest.emptyRoot())));

        ImportOpenApiResponse.Preview preview = service.previewOpenApi(PROJECT_ID.value(), LINE_ID.value(),
                document(), PRINCIPAL);

        assertThat(preview.conflicts())
                .anyMatch(conflict -> "AMBIGUOUS_SETTINGS_MATCH".equals(conflict.reason()));
        verify(store, never()).apply(any());
    }
}
