package io.specferry.apps.server.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.apps.server.api.dto.ChangeItemDto;
import io.specferry.apps.server.api.dto.ChangeRequestDto;
import io.specferry.apps.server.api.dto.ChangeResponse;
import io.specferry.apps.server.api.dto.DuplicateSettingsConflict;
import io.specferry.apps.server.api.dto.LineDiagnosticsResponse;
import io.specferry.apps.server.api.dto.RepairDuplicateSettingsRequestDto;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.service.ChangeService;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.LineHead;
import io.specferry.core.model.revision.LineNotFoundException;
import io.specferry.core.model.revision.RevisionConflict;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.model.revision.StoredObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 协作线诊断与重复 SETTINGS 修复服务单元测试（09-B01/10-B01）。
 *
 * <p>诊断覆盖无冲突、重复 SETTINGS 候选与建议保留规则、结构异常只读报告、线不存在 404 与
 * 项目不存在 422；修复覆盖生成删除除保留项外全部 SETTINGS 的 ChangeRequestDto、非法保留项/
 * 数量不足/非法幂等键/水位冲突传播。全部使用 mock 存储与 ChangeService，不依赖数据库。
 */
class LineDiagnosticsServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final ObjectId PROJECT_ID = ObjectId.newId();
    private static final ObjectId LINE_ID = ObjectId.newId();
    private static final ObjectId USER_ID = ObjectId.newId();
    private static final String PRINCIPAL = "alice";
    private static final String IDEMPOTENCY_KEY = "8f14e45f-ea5b-4b3c-9a3e-0f2d1c3b4a5f";

    private final RevisionStore store = mock(RevisionStore.class);
    private final UserDirectory userDirectory = mock(UserDirectory.class);
    private final ProjectAccessGuard accessGuard = mock(ProjectAccessGuard.class);
    private final ChangeService changeService = mock(ChangeService.class);

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> providerReturning(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        when(provider.getObject()).thenReturn(value);
        return provider;
    }

    private static ObjectProvider<JdbcTemplate> noJdbcProvider() {
        return providerReturning(null);
    }

    private LineDiagnosticsServiceImpl newService(ObjectProvider<JdbcTemplate> jdbcProvider) {
        return new LineDiagnosticsServiceImpl(providerReturning(store), providerReturning(userDirectory),
                providerReturning(accessGuard), jdbcProvider, changeService);
    }

    @BeforeEach
    void stubActor() {
        when(userDirectory.requireByUsername(PRINCIPAL))
                .thenReturn(new UserDirectory.UserRecord(USER_ID, "Alice", false));
    }

    private static Sha256Digest root() {
        return Sha256Digest.of("diagnostics-root".getBytes(StandardCharsets.UTF_8));
    }

    private static StoredObject settings(ObjectId id, String orderKey, ObjectNode payload) {
        return new StoredObject(id, ObjectKind.SETTINGS, null, orderKey, payload);
    }

    /** 模拟 JdbcTemplate：project 查询返回一行；object_head 按 objectId 返回 rev，查不到返回空。 */
    private static JdbcTemplate fakeJdbc(Map<String, Long> headRevs, ObjectId existingProject) {
        return new JdbcTemplate() {
            @Override
            public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
                try {
                    if (sql.contains("FROM project")) {
                        return List.of(rowMapper.mapRow(resultSet(existingProject.toBytes(), null), 0));
                    }
                    if (sql.contains("FROM object_head")) {
                        ObjectId objectId = ObjectId.fromBytes((byte[]) args[2]);
                        Long rev = headRevs.get(objectId.value());
                        if (rev == null) {
                            return List.of();
                        }
                        return List.of(rowMapper.mapRow(resultSet(objectId.toBytes(), rev), 0));
                    }
                    return List.of();
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
    }

    private static JdbcTemplate missingProjectJdbc() {
        return new JdbcTemplate() {
            @Override
            public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
                return List.of();
            }
        };
    }

    private static ResultSet resultSet(byte[] idBytes, Long rev) {
        return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                new Class<?>[] {ResultSet.class}, (proxy, method, args) -> {
                    if ("getBytes".equals(method.getName())) {
                        return idBytes;
                    }
                    if ("getLong".equals(method.getName())) {
                        return rev == null ? 0L : rev;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static ObjectNode operationPayload(String method, String path) {
        ObjectNode payload = MAPPER.createObjectNode();
        ObjectNode contract = payload.putObject("contract");
        if (method != null) {
            contract.put("method", method);
        }
        if (path != null) {
            contract.put("path", path);
        }
        return payload;
    }

    @Test
    void diagnoseHealthyLineReturnsNoConflicts() {
        Sha256Digest root = root();
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.of(new LineHead(3L, root)));
        StoredObject settings = settings(ObjectId.newId(), "0000",
                MAPPER.createObjectNode().put("name", "默认设置"));
        ObjectId folderId = ObjectId.newId();
        StoredObject folder = new StoredObject(folderId, ObjectKind.FOLDER, null, "0001",
                MAPPER.createObjectNode().put("name", "orders"));
        StoredObject operation = new StoredObject(ObjectId.newId(), ObjectKind.OPERATION, folderId, "0002",
                operationPayload("GET", "/orders"));
        when(store.loadByKind(PROJECT_ID, LINE_ID, ObjectKind.SETTINGS)).thenReturn(List.of(settings));
        when(store.loadAll(PROJECT_ID, LINE_ID)).thenReturn(List.of(settings, folder, operation));

        LineDiagnosticsResponse response = newService(noJdbcProvider())
                .diagnose(PROJECT_ID.value(), LINE_ID.value(), PRINCIPAL);

        assertThat(response.projectId()).isEqualTo(PROJECT_ID.value());
        assertThat(response.lineId()).isEqualTo(LINE_ID.value());
        assertThat(response.headRev()).isEqualTo(3L);
        assertThat(response.rootHash()).isEqualTo(root.toHex());
        assertThat(response.healthy()).isTrue();
        assertThat(response.conflicts()).isEmpty();
        assertThat(response.repairEndpoint()).isNull();
        verify(accessGuard).checkContractRead(PROJECT_ID, USER_ID);
        verify(store, never()).apply(any());
        verifyNoInteractions(changeService);
    }

    @Test
    void diagnoseDuplicateSettingsReportsCandidatesAndPrefersManualContent() {
        Sha256Digest root = root();
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.of(new LineHead(7L, root)));
        ObjectId idA = ObjectId.newId();
        ObjectId idB = ObjectId.newId();
        ObjectId idC = ObjectId.newId();
        StoredObject a = settings(idA, "0000", MAPPER.createObjectNode().put("title", "A"));
        ObjectNode manualPayload = MAPPER.createObjectNode();
        manualPayload.putObject("manual").put("summary", "人工维护设置");
        StoredObject b = settings(idB, "0001", manualPayload);
        StoredObject c = settings(idC, "0002", MAPPER.createObjectNode().put("title", "C"));
        when(store.loadByKind(PROJECT_ID, LINE_ID, ObjectKind.SETTINGS)).thenReturn(List.of(a, b, c));
        when(store.loadAll(PROJECT_ID, LINE_ID)).thenReturn(List.of(a, b, c));
        JdbcTemplate jdbc = fakeJdbc(Map.of(idA.value(), 10L, idB.value(), 5L, idC.value(), 20L), PROJECT_ID);

        LineDiagnosticsResponse response = newService(providerReturning(jdbc))
                .diagnose(PROJECT_ID.value(), LINE_ID.value(), PRINCIPAL);

        assertThat(response.healthy()).isFalse();
        assertThat(response.conflicts()).hasSize(1);
        DuplicateSettingsConflict conflict = response.conflicts().get(0);
        assertThat(conflict.type()).isEqualTo(DuplicateSettingsConflict.TYPE_DUPLICATE_SETTINGS);
        assertThat(conflict.message()).contains("3 个").contains(idB.value());
        assertThat(conflict.candidates()).hasSize(3);
        assertThat(conflict.candidates())
                .extracting(DuplicateSettingsConflict.Candidate::objectId,
                        DuplicateSettingsConflict.Candidate::rev,
                        DuplicateSettingsConflict.Candidate::title,
                        DuplicateSettingsConflict.Candidate::recommendedKeep)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(idA.value(), 10L, "A", false),
                        org.assertj.core.groups.Tuple.tuple(idB.value(), 5L, "人工维护设置", true),
                        org.assertj.core.groups.Tuple.tuple(idC.value(), 20L, "C", false));
        assertThat(response.repairEndpoint()).isEqualTo("/api/v1/projects/" + PROJECT_ID.value()
                + "/lines/" + LINE_ID.value() + "/diagnostics/repair-duplicate-settings");
        assertThat(response.repairHint()).contains("keepObjectId");
        verify(store, never()).apply(any());
        verifyNoInteractions(changeService);
    }

    @Test
    void diagnoseDuplicateSettingsWithoutManualPicksHighestRev() {
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.of(new LineHead(2L, root())));
        ObjectId idA = ObjectId.newId();
        ObjectId idB = ObjectId.newId();
        StoredObject a = settings(idA, "0000", MAPPER.createObjectNode().put("title", "A"));
        StoredObject b = settings(idB, "0001", MAPPER.createObjectNode().put("title", "B"));
        when(store.loadByKind(PROJECT_ID, LINE_ID, ObjectKind.SETTINGS)).thenReturn(List.of(a, b));
        when(store.loadAll(PROJECT_ID, LINE_ID)).thenReturn(List.of(a, b));
        // idA 查不到 object_head.rev（null），idB rev=9：应保留 rev 最大的 idB
        JdbcTemplate jdbc = fakeJdbc(Map.of(idB.value(), 9L), PROJECT_ID);

        LineDiagnosticsResponse response = newService(providerReturning(jdbc))
                .diagnose(PROJECT_ID.value(), LINE_ID.value(), PRINCIPAL);

        DuplicateSettingsConflict conflict = response.conflicts().get(0);
        assertThat(conflict.candidates())
                .filteredOn(DuplicateSettingsConflict.Candidate::recommendedKeep)
                .extracting(DuplicateSettingsConflict.Candidate::objectId)
                .containsExactly(idB.value());
        assertThat(conflict.candidates())
                .filteredOn(candidate -> candidate.objectId().equals(idA.value()))
                .extracting(DuplicateSettingsConflict.Candidate::rev)
                .containsExactly((Long) null);
    }

    @Test
    void diagnoseReportsStructuralConflictsWithoutThrowing() {
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.of(new LineHead(4L, root())));
        ObjectId folderId = ObjectId.newId();
        ObjectId missingParentId = ObjectId.newId();
        ObjectId xId = ObjectId.newId();
        ObjectId yId = ObjectId.newId();
        StoredObject settings = settings(ObjectId.newId(), "0000", MAPPER.createObjectNode().put("title", "S"));
        StoredObject folder = new StoredObject(folderId, ObjectKind.FOLDER, null, "0001",
                MAPPER.createObjectNode().put("name", "root"));
        StoredObject badOperation = new StoredObject(ObjectId.newId(), ObjectKind.OPERATION, folderId, "0002",
                operationPayload(null, "orders"));
        StoredObject missingParent = new StoredObject(ObjectId.newId(), ObjectKind.DOCUMENT, missingParentId,
                "0003", MAPPER.createObjectNode().put("title", "悬空父目录"));
        StoredObject nonFolderChild = new StoredObject(ObjectId.newId(), ObjectKind.DOCUMENT, badOperation.id(),
                "0004", MAPPER.createObjectNode().put("title", "父对象不是目录"));
        StoredObject x = new StoredObject(xId, ObjectKind.FOLDER, yId, "0005",
                MAPPER.createObjectNode().put("name", "X"));
        StoredObject y = new StoredObject(yId, ObjectKind.FOLDER, xId, "0006",
                MAPPER.createObjectNode().put("name", "Y"));
        when(store.loadByKind(PROJECT_ID, LINE_ID, ObjectKind.SETTINGS)).thenReturn(List.of(settings));
        when(store.loadAll(PROJECT_ID, LINE_ID))
                .thenReturn(List.of(settings, folder, badOperation, missingParent, nonFolderChild, x, y));

        LineDiagnosticsResponse response = newService(noJdbcProvider())
                .diagnose(PROJECT_ID.value(), LINE_ID.value(), PRINCIPAL);

        assertThat(response.healthy()).isFalse();
        assertThat(response.repairEndpoint()).isNull();
        assertThat(response.conflicts()).extracting(DuplicateSettingsConflict::type)
                .contains("OPERATION_MISSING_METHOD", "OPERATION_MISSING_PATH", "PARENT_NOT_FOUND",
                        "PARENT_NOT_FOLDER", "PARENT_CYCLE");
        assertThat(response.conflicts()).allSatisfy(conflict -> assertThat(conflict.candidates()).isEmpty());
    }

    @Test
    void diagnoseMissingLineReturnsLineNotFound() {
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> newService(noJdbcProvider())
                .diagnose(PROJECT_ID.value(), LINE_ID.value(), PRINCIPAL))
                .isInstanceOf(LineNotFoundException.class);
        verify(store, never()).loadByKind(any(), any(), any());
        verifyNoInteractions(changeService);
    }

    @Test
    void diagnoseMissingProjectReturnsValidationFailureBeforeAuthorization() {
        assertThatThrownBy(() -> newService(providerReturning(missingProjectJdbc()))
                .diagnose(PROJECT_ID.value(), LINE_ID.value(), PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("projectId"));
        verifyNoInteractions(accessGuard);
    }

    @Test
    void repairDeletesAllActiveSettingsExceptKeepAndDelegatesToChangeService() {
        Sha256Digest root = root();
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.of(new LineHead(5L, root)));
        StoredObject keep = settings(ObjectId.newId(), "0000", MAPPER.createObjectNode().put("title", "保留"));
        StoredObject duplicate1 = settings(ObjectId.newId(), "0001", MAPPER.createObjectNode().put("title", "重复1"));
        StoredObject duplicate2 = settings(ObjectId.newId(), "0002", MAPPER.createObjectNode().put("title", "重复2"));
        when(store.loadByKind(PROJECT_ID, LINE_ID, ObjectKind.SETTINGS))
                .thenReturn(List.of(keep, duplicate1, duplicate2));
        ChangeResponse expected = new ChangeResponse(6L, root.toHex(), false, 6L, root.toHex());
        when(changeService.submit(eq(PROJECT_ID.value()), eq(LINE_ID.value()), eq(IDEMPOTENCY_KEY),
                any(ChangeRequestDto.class), eq(PRINCIPAL))).thenReturn(expected);

        ChangeResponse response = newService(noJdbcProvider()).repairDuplicateSettings(
                PROJECT_ID.value(), LINE_ID.value(), IDEMPOTENCY_KEY,
                new RepairDuplicateSettingsRequestDto(keep.id().value(), 5L), PRINCIPAL);

        assertThat(response).isEqualTo(expected);
        ArgumentCaptor<ChangeRequestDto> captor = ArgumentCaptor.forClass(ChangeRequestDto.class);
        verify(changeService).submit(eq(PROJECT_ID.value()), eq(LINE_ID.value()), eq(IDEMPOTENCY_KEY),
                captor.capture(), eq(PRINCIPAL));
        ChangeRequestDto request = captor.getValue();
        assertThat(request.expectedRev()).isEqualTo(5L);
        assertThat(request.changes()).hasSize(2)
                .allMatch(item -> ChangeItemDto.OP_DELETE.equals(item.op()))
                .allSatisfy(item -> {
                    assertThat(item.object()).isNull();
                    assertThat(item.ifDigest()).isNull();
                });
        assertThat(request.changes()).extracting(ChangeItemDto::id)
                .containsExactlyInAnyOrder(duplicate1.id().value(), duplicate2.id().value());
        // 修复是写操作：授权由 ChangeService.submit 内部完成，本服务不额外做读/写授权
        verifyNoInteractions(accessGuard);
        verify(store, never()).apply(any());
    }

    @Test
    void repairRejectsUnknownKeepObjectId() {
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.of(new LineHead(5L, root())));
        StoredObject first = settings(ObjectId.newId(), "0000", MAPPER.createObjectNode().put("title", "A"));
        StoredObject second = settings(ObjectId.newId(), "0001", MAPPER.createObjectNode().put("title", "B"));
        when(store.loadByKind(PROJECT_ID, LINE_ID, ObjectKind.SETTINGS)).thenReturn(List.of(first, second));

        assertThatThrownBy(() -> newService(noJdbcProvider()).repairDuplicateSettings(
                PROJECT_ID.value(), LINE_ID.value(), IDEMPOTENCY_KEY,
                new RepairDuplicateSettingsRequestDto(ObjectId.newId().value(), 5L), PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("keepObjectId"));
        verifyNoInteractions(changeService);
    }

    @Test
    void repairRejectsWhenActiveSettingsLessThanTwo() {
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.of(new LineHead(5L, root())));
        StoredObject only = settings(ObjectId.newId(), "0000", MAPPER.createObjectNode().put("title", "唯一"));
        when(store.loadByKind(PROJECT_ID, LINE_ID, ObjectKind.SETTINGS)).thenReturn(List.of(only));

        assertThatThrownBy(() -> newService(noJdbcProvider()).repairDuplicateSettings(
                PROJECT_ID.value(), LINE_ID.value(), IDEMPOTENCY_KEY,
                new RepairDuplicateSettingsRequestDto(only.id().value(), 5L), PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("settings"));
        verifyNoInteractions(changeService);
    }

    @Test
    void repairRejectsWhenNoActiveSettings() {
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.of(new LineHead(5L, root())));
        when(store.loadByKind(PROJECT_ID, LINE_ID, ObjectKind.SETTINGS)).thenReturn(List.of());

        assertThatThrownBy(() -> newService(noJdbcProvider()).repairDuplicateSettings(
                PROJECT_ID.value(), LINE_ID.value(), IDEMPOTENCY_KEY,
                new RepairDuplicateSettingsRequestDto(ObjectId.newId().value(), 5L), PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("settings"));
        verifyNoInteractions(changeService);
    }

    @Test
    void repairRejectsMissingLine() {
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> newService(noJdbcProvider()).repairDuplicateSettings(
                PROJECT_ID.value(), LINE_ID.value(), IDEMPOTENCY_KEY,
                new RepairDuplicateSettingsRequestDto(ObjectId.newId().value(), 5L), PRINCIPAL))
                .isInstanceOf(LineNotFoundException.class);
        verifyNoInteractions(changeService);
    }

    @Test
    void repairDelegatesExpectedRevMismatchToChangeService() {
        when(store.head(PROJECT_ID, LINE_ID)).thenReturn(Optional.of(new LineHead(5L, root())));
        StoredObject keep = settings(ObjectId.newId(), "0000", MAPPER.createObjectNode().put("title", "A"));
        StoredObject duplicate = settings(ObjectId.newId(), "0001", MAPPER.createObjectNode().put("title", "B"));
        when(store.loadByKind(PROJECT_ID, LINE_ID, ObjectKind.SETTINGS)).thenReturn(List.of(keep, duplicate));
        when(changeService.submit(any(), any(), any(), any(), any()))
                .thenThrow(new RevisionConflict(RevisionConflict.Reason.EXPECTED_REV_MISMATCH, null, 5L));

        assertThatThrownBy(() -> newService(noJdbcProvider()).repairDuplicateSettings(
                PROJECT_ID.value(), LINE_ID.value(), IDEMPOTENCY_KEY,
                new RepairDuplicateSettingsRequestDto(keep.id().value(), 4L), PRINCIPAL))
                .isInstanceOfSatisfying(RevisionConflict.class,
                        ex -> assertThat(ex.reason()).isEqualTo(RevisionConflict.Reason.EXPECTED_REV_MISMATCH));
        ArgumentCaptor<ChangeRequestDto> captor = ArgumentCaptor.forClass(ChangeRequestDto.class);
        verify(changeService).submit(eq(PROJECT_ID.value()), eq(LINE_ID.value()), eq(IDEMPOTENCY_KEY),
                captor.capture(), eq(PRINCIPAL));
        assertThat(captor.getValue().expectedRev()).isEqualTo(4L);
    }

    @Test
    void repairRejectsInvalidIdempotencyKeyBeforeTouchingStore() {
        assertThatThrownBy(() -> newService(noJdbcProvider()).repairDuplicateSettings(
                PROJECT_ID.value(), LINE_ID.value(), "not-a-uuid",
                new RepairDuplicateSettingsRequestDto(ObjectId.newId().value(), 5L), PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("Idempotency-Key"));
        verifyNoInteractions(store, changeService);
    }

    @Test
    void repairRejectsMalformedKeepObjectId() {
        assertThatThrownBy(() -> newService(noJdbcProvider()).repairDuplicateSettings(
                PROJECT_ID.value(), LINE_ID.value(), IDEMPOTENCY_KEY,
                new RepairDuplicateSettingsRequestDto("not-an-object-id", 5L), PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("keepObjectId"));
        verifyNoInteractions(store, changeService);
    }

    @Test
    void repairRejectsNegativeExpectedRev() {
        assertThatThrownBy(() -> newService(noJdbcProvider()).repairDuplicateSettings(
                PROJECT_ID.value(), LINE_ID.value(), IDEMPOTENCY_KEY,
                new RepairDuplicateSettingsRequestDto(ObjectId.newId().value(), -1L), PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("expectedRev"));
        verifyNoInteractions(store, changeService);
    }
}
