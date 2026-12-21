package io.specferry.apps.server.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.specferry.apps.server.api.dto.OpenApiExportPreview.Selection;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.revision.LineHead;
import io.specferry.core.model.revision.RevisionConflict;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.model.revision.StoredObject;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ExportSelectionTest {
    private final ObjectId project = ObjectId.newId();
    private final ObjectId line = ObjectId.newId();
    private final ObjectId actor = ObjectId.newId();
    private final RevisionStore store = mock(RevisionStore.class);
    private final ProjectAccessGuard guard = mock(ProjectAccessGuard.class);
    private final UserDirectory users = mock(UserDirectory.class);
    private final ImportExportServiceImpl service =
            new ImportExportServiceImpl(provider(store), provider(users), provider(guard));

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T object) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(object);
        when(provider.getObject()).thenReturn(object);
        return provider;
    }

    private StoredObject operation(String order) {
        var payload = new ObjectMapper().createObjectNode().put("protocol", "http");
        payload.putObject("manual").put("summary", "同名");
        payload.putObject("contract").put("method", "get").put("path", "/orders").put("operationId", "read" + order);
        return new StoredObject(ObjectId.newId(), ObjectKind.OPERATION, null, order, payload);
    }

    @Test
    void previewAndDownloadRequireTheSameScopeRevisionAndOneOfTheCandidates() {
        var first = operation("1");
        var second = operation("2");
        when(users.requireByUsername("member")).thenReturn(new UserDirectory.UserRecord(actor, "member", false));
        when(store.head(project, line)).thenReturn(Optional.of(new LineHead(3L, ObjectDigest.emptyRoot())));
        when(store.loadAtRevision(project, line, 3L)).thenReturn(List.of(second, first));
        String p = project.value();
        String l = line.value();
        var preview = service.previewExport(p, l, "member", null);
        assertThat(preview.rev()).isEqualTo(3L);
        assertThat(preview.conflicts().get(0).candidates()).extracting("id")
                .containsExactly(first.id().value(), second.id().value());
        assertThatThrownBy(() -> service.exportOpenApi(p, l, "json", "member"))
                .isInstanceOf(ChangeValidationException.class);
        for (var keep : List.of(List.of(ObjectId.newId().value()), List.of(first.id().value(), second.id().value()))) {
            assertThatThrownBy(() -> service.exportOpenApi(p, l, "json", "member", new Selection(3L, keep)))
                    .isInstanceOf(ChangeValidationException.class);
        }
        var choice = new Selection(3L, List.of(second.id().value()));
        var losses = service.previewExport(p, l, "member", choice).losses();
        assertThat(losses.get(0).objectId()).isEqualTo(first.id().value());
        for (String format : List.of("json", "yaml")) {
            var file = service.exportOpenApi(p, l, format, "member", choice);
            assertThat(file.body()).contains("read2").doesNotContain("read1");
            assertThat(file.warningCount()).isEqualTo(1);
        }
        when(store.head(project, line)).thenReturn(Optional.of(new LineHead(4L, ObjectDigest.emptyRoot())));
        assertThatThrownBy(() -> service.exportOpenApi(p, l, "yaml", "member", choice))
                .isInstanceOf(RevisionConflict.class);
        doThrow(new AccessDeniedException("revoked")).when(guard).checkLineRead(project, line, actor);
        assertThatThrownBy(() -> service.previewExport(p, l, "member", null)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.exportOpenApi(p, l, "json", "member", choice))
                .isInstanceOf(AccessDeniedException.class);
    }
}
