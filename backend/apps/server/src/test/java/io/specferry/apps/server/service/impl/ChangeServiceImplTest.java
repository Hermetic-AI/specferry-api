package io.specferry.apps.server.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.apps.server.api.dto.ChangeItemDto;
import io.specferry.apps.server.api.dto.ChangeRequestDto;
import io.specferry.apps.server.api.dto.ChangeResponse;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.auth.UserDirectory;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.core.model.CanonicalJson;
import io.specferry.core.model.IrObjectMapper;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.ChangeCommand;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.ChangeResult;
import io.specferry.core.model.revision.LineHead;
import io.specferry.core.model.revision.ReplayedChange;
import io.specferry.core.model.revision.RevisionConflict;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.model.revision.StoredObject;
import io.specferry.core.policy.Action;
import io.specferry.core.policy.AuthenticationFailed;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 变更提交服务单元测试：命令构建、请求语义摘要的确定性、幂等重放与冲突、输入校验、
 * 提交主体解析与 RBAC 前置（docs/04 §2–§3）。
 * {@link RevisionStore}、{@link UserDirectory}、{@link ProjectAccessGuard} 用 Mockito mock
 * （真实实现由 adapters/mysql 与 auth 自动配置在运行时提供）。
 */
class ChangeServiceImplTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String PROJECT_ID = ObjectId.newId().value();
    private static final String LINE_ID = ObjectId.newId().value();
    private static final String PRINCIPAL = "alice";
    private static final String IDEMPOTENCY_KEY = "8f14e45f-ea5b-4b3c-9a3e-0f2d1c3b4a5f";
    private static final long EXPECTED_REV = 3L;

    /** identity 表解析出的真实用户 ID（docs/04 §2）：提交主体不再由主体名派生。 */
    private static final ObjectId USER_ID = ObjectId.newId();

    private final RevisionStore store = mock(RevisionStore.class);
    private final UserDirectory userDirectory = mock(UserDirectory.class);
    private final ProjectAccessGuard accessGuard = mock(ProjectAccessGuard.class);
    /** 守卫缺席（无 DB 测试上下文）时的提供器：getIfAvailable 返回 null，ifAvailable 不消费。 */
    @SuppressWarnings("unchecked")
    private final ObjectProvider<ProjectAccessGuard> guardProvider = mock(ObjectProvider.class);
    private final ChangeServiceImpl service = new ChangeServiceImpl(
            providerReturning(store), providerReturning(userDirectory), guardProvider, new ObjectMapper());

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> providerReturning(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        when(provider.getObject()).thenReturn(value);
        return provider;
    }

    /** 默认夹具：主体名可解析为真实用户 ID（unknownPrincipal 用例会在用例内改写桩）。 */
    @BeforeEach
    void stubActorResolution() {
        directoryResolvesPrincipal();
        // P2-07 增量读取：mock 存储按 loadAll 的桩结果模拟批量过滤方法
        when(store.loadByIds(any(), any(), any())).thenAnswer(invocation -> {
            java.util.Set<ObjectId> ids = invocation.getArgument(2);
            return store.loadAll(invocation.getArgument(0), invocation.getArgument(1)).stream()
                    .filter(o -> ids.contains(o.id())).toList();
        });
        when(store.loadByKind(any(), any(), any())).thenAnswer(invocation -> {
            io.specferry.core.model.ObjectKind kind = invocation.getArgument(2);
            return store.loadAll(invocation.getArgument(0), invocation.getArgument(1)).stream()
                    .filter(o -> o.kind() == kind).toList();
        });
        when(store.loadChildren(any(), any(), any())).thenAnswer(invocation -> {
            java.util.Set<ObjectId> parentIds = invocation.getArgument(2);
            return store.loadAll(invocation.getArgument(0), invocation.getArgument(1)).stream()
                    .filter(o -> o.parentId() != null && parentIds.contains(o.parentId())).toList();
        });
    }

    /** 构造合法的扁平 IR 对象（docs/01 §2），内容与摘要计算无关紧要，结构合法即可。 */
    private static ObjectNode upsertObject() {
        ObjectNode object = MAPPER.createObjectNode();
        object.put("irVersion", 1);
        object.put("id", ObjectId.newId().value());
        object.put("kind", "document");
        object.putNull("parentId");
        object.put("orderKey", "0001");
        object.put("title", "示例接口文档");
        return object;
    }

    private static ChangeRequestDto upsertRequest(ObjectNode object) {
        return new ChangeRequestDto(EXPECTED_REV,
                List.of(new ChangeItemDto(ChangeItemDto.OP_UPSERT, object, null, null)));
    }

    /** 按服务约定独立重建语义请求形态 {op, object|id, ifDigest}。 */
    private static ObjectNode upsertSemanticItem(ObjectNode object) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("op", ChangeItemDto.OP_UPSERT);
        node.set("object", object);
        return node;
    }

    /** 与服务实现无关地推导期望的 inputHash，钉住语义摘要的格式。 */
    private static Sha256Digest expectedInputHash(long expectedRev, List<ObjectNode> itemNodes) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("expectedRev", expectedRev);
        ArrayNode changes = root.putArray("changes");
        itemNodes.forEach(changes::add);
        return Sha256Digest.of(CanonicalJson.canonicalize(root));
    }

    private void findByIdemKeyReturnsNothing() {
        when(store.findByIdemKey(any(ObjectId.class), any(ObjectId.class), any(ObjectId.class), any(UUID.class)))
                .thenReturn(Optional.empty());
    }

    private void directoryResolvesPrincipal() {
        when(userDirectory.requireByUsername(PRINCIPAL))
                .thenReturn(new UserDirectory.UserRecord(USER_ID, "Alice", false));
    }

    @Test
    void validUpsertIsForwardedAsCommand() {
        findByIdemKeyReturnsNothing();
        directoryResolvesPrincipal();
        ObjectNode object = upsertObject();
        when(store.apply(any(ChangeCommand.class)))
                .thenReturn(new ChangeResult(5, ObjectDigest.emptyRoot(), false));
        UUID idemKey = UUID.randomUUID();

        ChangeResponse response = service.submit(PROJECT_ID, LINE_ID, idemKey.toString(), upsertRequest(object),
                PRINCIPAL);

        ArgumentCaptor<ChangeCommand> captor = ArgumentCaptor.forClass(ChangeCommand.class);
        verify(store).apply(captor.capture());
        ChangeCommand command = captor.getValue();
        assertThat(command.projectId().value()).isEqualTo(PROJECT_ID);
        assertThat(command.lineId().value()).isEqualTo(LINE_ID);
        assertThat(command.actorId()).isEqualTo(USER_ID);
        assertThat(command.idemKey()).isEqualTo(idemKey);
        assertThat(command.expectedRev()).isEqualTo(EXPECTED_REV);
        assertThat(command.ops()).hasSize(1);
        assertThat(command.ops().get(0)).isEqualTo(new ChangeOp.Upsert(IrObjectMapper.fromFlat(object), null));
        assertThat(command.inputHash())
                .isEqualTo(expectedInputHash(EXPECTED_REV, List.of(upsertSemanticItem(object))));
        assertThat(response.rev()).isEqualTo(5);
        assertThat(response.replay()).isFalse();
    }

    @Test
    void sameSemanticRequestYieldsSameInputHash() {
        findByIdemKeyReturnsNothing();
        directoryResolvesPrincipal();
        ObjectNode object = upsertObject();
        ChangeRequestDto request = upsertRequest(object);
        when(store.apply(any(ChangeCommand.class)))
                .thenReturn(new ChangeResult(1, ObjectDigest.emptyRoot(), false));

        service.submit(PROJECT_ID, LINE_ID, UUID.randomUUID().toString(), request, PRINCIPAL);
        service.submit(PROJECT_ID, LINE_ID, UUID.randomUUID().toString(), request, PRINCIPAL);

        ArgumentCaptor<ChangeCommand> captor = ArgumentCaptor.forClass(ChangeCommand.class);
        verify(store, times(2)).apply(captor.capture());
        assertThat(captor.getAllValues().get(0).inputHash())
                .isEqualTo(captor.getAllValues().get(1).inputHash())
                .isEqualTo(expectedInputHash(EXPECTED_REV, List.of(upsertSemanticItem(object))));
    }

    @Test
    void sameIdempotencyKeyWithSameHashReplaysOriginalRevision() {
        directoryResolvesPrincipal();
        ObjectNode object = upsertObject();
        Sha256Digest inputHash = expectedInputHash(EXPECTED_REV, List.of(upsertSemanticItem(object)));
        Sha256Digest rootHash = ObjectDigest.tombstone();
        when(store.findByIdemKey(any(ObjectId.class), any(ObjectId.class), any(ObjectId.class), any(UUID.class)))
                .thenReturn(Optional.of(new ReplayedChange(7, inputHash)));
        when(store.head(any(ObjectId.class), any(ObjectId.class)))
                .thenReturn(Optional.of(new LineHead(7, rootHash)));

        ChangeResponse response = service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, upsertRequest(object),
                PRINCIPAL);

        assertThat(response.rev()).isEqualTo(7);
        assertThat(response.replay()).isTrue();
        assertThat(response.rootHash()).isEqualTo(rootHash.toHex());
        verify(store, never()).apply(any());
    }

    @Test
    void replayWithEmptyHeadUsesEmptyRoot() {
        directoryResolvesPrincipal();
        ObjectNode object = upsertObject();
        Sha256Digest inputHash = expectedInputHash(EXPECTED_REV, List.of(upsertSemanticItem(object)));
        when(store.findByIdemKey(any(ObjectId.class), any(ObjectId.class), any(ObjectId.class), any(UUID.class)))
                .thenReturn(Optional.of(new ReplayedChange(7, inputHash)));
        when(store.head(any(ObjectId.class), any(ObjectId.class))).thenReturn(Optional.empty());

        ChangeResponse response = service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, upsertRequest(object),
                PRINCIPAL);

        assertThat(response.replay()).isTrue();
        assertThat(response.rootHash()).isEqualTo(ObjectDigest.emptyRoot().toHex());
    }

    @Test
    void sameIdempotencyKeyWithDifferentHashConflicts() {
        directoryResolvesPrincipal();
        ObjectNode object = upsertObject();
        Sha256Digest otherHash = Sha256Digest.of(new byte[] {1});
        when(store.findByIdemKey(any(ObjectId.class), any(ObjectId.class), any(ObjectId.class), any(UUID.class)))
                .thenReturn(Optional.of(new ReplayedChange(7, otherHash)));

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, upsertRequest(object),
                PRINCIPAL))
                .isInstanceOfSatisfying(RevisionConflict.class,
                        conflict -> assertThat(conflict.reason())
                                .isEqualTo(RevisionConflict.Reason.IDEM_KEY_CONFLICT));
    }

    @Test
    void invalidIdempotencyKeyIsRejected() {
        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, "not-a-uuid", upsertRequest(upsertObject()),
                PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("Idempotency-Key"));
    }

    @Test
    void invalidProjectIdIsRejected() {
        assertThatThrownBy(() -> service.submit("nope", LINE_ID, IDEMPOTENCY_KEY, upsertRequest(upsertObject()),
                PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("projectId"));
    }

    @Test
    void invalidIrObjectIsRejectedWithFieldPath() {
        directoryResolvesPrincipal();
        ObjectNode badObject = upsertObject().put("irVersion", 2);
        ChangeRequestDto request = new ChangeRequestDto(EXPECTED_REV,
                List.of(new ChangeItemDto(ChangeItemDto.OP_UPSERT, badObject, null, null)));

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, request, PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("changes[0].object.irVersion"));
    }

    @Test
    void upsertWithoutObjectIsRejected() {
        ChangeRequestDto request = new ChangeRequestDto(EXPECTED_REV,
                List.of(new ChangeItemDto(ChangeItemDto.OP_UPSERT, null, null, null)));

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, request, PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("changes[0].object"));
    }

    @Test
    void deleteWithoutIdIsRejected() {
        ChangeRequestDto request = new ChangeRequestDto(EXPECTED_REV,
                List.of(new ChangeItemDto(ChangeItemDto.OP_DELETE, null, null, null)));

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, request, PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("changes[0].id"));
    }

    @Test
    void malformedIfDigestIsRejected() {
        ChangeRequestDto request = new ChangeRequestDto(EXPECTED_REV,
                List.of(new ChangeItemDto(ChangeItemDto.OP_UPSERT, upsertObject(), null, "xyz")));

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, request, PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("changes[0].ifDigest"));
    }

    @Test
    void unknownPrincipalIsRejectedAsUnauthenticated() {
        // 主体名在 identity 表中不存在（或已停用）→ 401 语义（docs/04 §2–§3）
        when(userDirectory.requireByUsername(PRINCIPAL)).thenThrow(new AuthenticationFailed("AUTH_UNKNOWN_SUBJECT"));

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, upsertRequest(upsertObject()),
                PRINCIPAL))
                .isInstanceOf(AuthenticationFailed.class);
        verify(store, never()).findByIdemKey(any(), any(), any(), any());
        verify(store, never()).apply(any());
    }

    @Test
    void deniedContractWriteIsRejectedBeforeStoreAccess() {
        // RBAC（docs/04 §2.2）：拒绝发生在幂等回查与写入之前
        directoryResolvesPrincipal();
        doThrow(new AccessDeniedException("没有执行该操作的权限"))
                .when(accessGuard).checkContractWrite(ObjectId.of(PROJECT_ID), USER_ID);
        @SuppressWarnings("unchecked")
        ObjectProvider<ProjectAccessGuard> present = mock(ObjectProvider.class);
        when(present.getIfAvailable()).thenReturn(accessGuard);
        ChangeServiceImpl guardedService = new ChangeServiceImpl(
                providerReturning(store), providerReturning(userDirectory), present, new ObjectMapper());

        assertThatThrownBy(() -> guardedService.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY,
                upsertRequest(upsertObject()), PRINCIPAL))
                .isInstanceOf(AccessDeniedException.class);
        verify(store, never()).findByIdemKey(any(), any(), any(), any());
        verify(store, never()).apply(any());
    }

    @Test
    void guardIsSkippedWhenAbsentSoMockedStoreContextsKeepWorking() {
        // 守卫缺席（无 DB 测试上下文）时跳过 RBAC，直接进入存储流程
        findByIdemKeyReturnsNothing();
        directoryResolvesPrincipal();
        when(store.apply(any(ChangeCommand.class)))
                .thenReturn(new ChangeResult(1, ObjectDigest.emptyRoot(), false));

        ChangeResponse response = service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, upsertRequest(upsertObject()),
                PRINCIPAL);

        assertThat(response.rev()).isEqualTo(1);
    }

    private void guardPresent() {
        when(guardProvider.getIfAvailable()).thenReturn(accessGuard);
    }

    /** 合法 HTTP operation 扁平对象；summary 为 null 时不带 manual 字段。 */
    private static ObjectNode operationObject(ObjectId id, String method, String path, String summary) {
        ObjectNode object = MAPPER.createObjectNode();
        object.put("irVersion", 1);
        object.put("id", id.value());
        object.put("kind", "operation");
        object.putNull("parentId");
        object.put("orderKey", "a100");
        object.put("protocol", "http");
        ObjectNode contract = object.putObject("contract");
        contract.put("method", method);
        contract.put("path", path);
        if (summary != null) {
            object.putObject("manual").put("summary", summary);
        }
        return object;
    }

    private static StoredObject storedFrom(ObjectNode flat) {
        var ir = IrObjectMapper.fromFlat(flat);
        return new StoredObject(ir.id(), ir.kind(), ir.parentId(), ir.orderKey(), ir.payload());
    }

    @Test
    void manualChangeWithoutManualWriteIsRejected() {
        guardPresent();
        findByIdemKeyReturnsNothing();
        doThrow(new AccessDeniedException("没有执行该操作的权限"))
                .when(accessGuard).authorize(ObjectId.of(PROJECT_ID), USER_ID, Action.MANUAL_WRITE);
        ObjectNode object = operationObject(ObjectId.newId(), "GET", "/orders", "查询订单");

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, upsertRequest(object),
                PRINCIPAL))
                .isInstanceOf(AccessDeniedException.class);
        verify(accessGuard).authorize(ObjectId.of(PROJECT_ID), USER_ID, Action.MANUAL_WRITE);
        verify(store, never()).apply(any());
    }

    @Test
    void manualFieldRemovalFromExistingOperationRequiresManualWrite() {
        guardPresent();
        findByIdemKeyReturnsNothing();
        ObjectId id = ObjectId.newId();
        ObjectNode oldObject = operationObject(id, "GET", "/orders", "查询订单");
        when(store.loadAll(ObjectId.of(PROJECT_ID), ObjectId.of(LINE_ID)))
                .thenReturn(List.of(storedFrom(oldObject)));
        doThrow(new AccessDeniedException("没有执行该操作的权限"))
                .when(accessGuard).authorize(ObjectId.of(PROJECT_ID), USER_ID, Action.MANUAL_WRITE);
        ObjectNode next = operationObject(id, "GET", "/orders", null);

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, upsertRequest(next),
                PRINCIPAL))
                .isInstanceOf(AccessDeniedException.class);
        verify(accessGuard).authorize(ObjectId.of(PROJECT_ID), USER_ID, Action.MANUAL_WRITE);
        verify(store, never()).apply(any());
    }

    @Test
    void contractUpdatePreservingExistingManualDoesNotRequireManualWrite() {
        guardPresent();
        findByIdemKeyReturnsNothing();
        ObjectId id = ObjectId.newId();
        ObjectNode oldObject = operationObject(id, "GET", "/orders", "查询订单");
        when(store.loadAll(ObjectId.of(PROJECT_ID), ObjectId.of(LINE_ID)))
                .thenReturn(List.of(storedFrom(oldObject)));
        when(store.apply(any(ChangeCommand.class)))
                .thenReturn(new ChangeResult(2, ObjectDigest.emptyRoot(), false));
        ObjectNode next = operationObject(id, "GET", "/orders/{id}", "查询订单");

        ChangeResponse response = service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, upsertRequest(next),
                PRINCIPAL);

        assertThat(response.rev()).isEqualTo(2);
        verify(accessGuard, never()).authorize(any(), any(), eq(Action.MANUAL_WRITE));
        verify(accessGuard, never()).authorize(any(), any(), eq(Action.TEST_WRITE));
        verify(store).apply(any(ChangeCommand.class));
    }

    @Test
    void testObjectWithoutTestWriteIsRejected() {
        guardPresent();
        findByIdemKeyReturnsNothing();
        doThrow(new AccessDeniedException("没有执行该操作的权限"))
                .when(accessGuard).authorize(ObjectId.of(PROJECT_ID), USER_ID, Action.TEST_WRITE);
        ObjectNode example = MAPPER.createObjectNode();
        example.put("irVersion", 1);
        example.put("id", ObjectId.newId().value());
        example.put("kind", "example");
        example.putNull("parentId");
        example.put("orderKey", "b200");
        example.put("title", "成功响应样例");

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, upsertRequest(example),
                PRINCIPAL))
                .isInstanceOf(AccessDeniedException.class);
        verify(accessGuard).authorize(ObjectId.of(PROJECT_ID), USER_ID, Action.TEST_WRITE);
        verify(store, never()).apply(any());
    }

    @Test
    void deleteWithManualContentRequiresManualWrite() {
        guardPresent();
        findByIdemKeyReturnsNothing();
        ObjectId id = ObjectId.newId();
        ObjectNode oldObject = operationObject(id, "GET", "/orders", "查询订单");
        when(store.loadAll(ObjectId.of(PROJECT_ID), ObjectId.of(LINE_ID)))
                .thenReturn(List.of(storedFrom(oldObject)));
        doThrow(new AccessDeniedException("没有执行该操作的权限"))
                .when(accessGuard).authorize(ObjectId.of(PROJECT_ID), USER_ID, Action.MANUAL_WRITE);
        ChangeRequestDto request = new ChangeRequestDto(EXPECTED_REV,
                List.of(new ChangeItemDto(ChangeItemDto.OP_DELETE, null, id.value(), null)));

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, request, PRINCIPAL))
                .isInstanceOf(AccessDeniedException.class);
        verify(accessGuard).authorize(ObjectId.of(PROJECT_ID), USER_ID, Action.MANUAL_WRITE);
        verify(store, never()).apply(any());
    }

    @Test
    void staleRevisionConflictFromStoreIsPropagatedWithoutRetry() {
        guardPresent();
        findByIdemKeyReturnsNothing();
        when(store.apply(any(ChangeCommand.class)))
                .thenThrow(new RevisionConflict(RevisionConflict.Reason.EXPECTED_REV_MISMATCH, null, 4));

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, upsertRequest(upsertObject()),
                PRINCIPAL))
                .isInstanceOfSatisfying(RevisionConflict.class,
                        conflict -> assertThat(conflict.reason())
                                .isEqualTo(RevisionConflict.Reason.EXPECTED_REV_MISMATCH));
        verify(store, times(1)).apply(any(ChangeCommand.class));
    }

    @Test
    void replayReturnsOriginalRootHashAndCurrentHead() {
        directoryResolvesPrincipal();
        ObjectNode object = upsertObject();
        Sha256Digest inputHash = expectedInputHash(EXPECTED_REV, List.of(upsertSemanticItem(object)));
        Sha256Digest originalRoot = Sha256Digest.of("original-root".getBytes());
        Sha256Digest currentRoot = Sha256Digest.of("current-root".getBytes());
        when(store.findByIdemKey(any(ObjectId.class), any(ObjectId.class), any(ObjectId.class), any(UUID.class)))
                .thenReturn(Optional.of(new ReplayedChange(7, inputHash, originalRoot)));
        when(store.head(any(ObjectId.class), any(ObjectId.class)))
                .thenReturn(Optional.of(new LineHead(9, currentRoot)));

        ChangeResponse response = service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, upsertRequest(object),
                PRINCIPAL);

        assertThat(response.rev()).isEqualTo(7);
        assertThat(response.rootHash()).isEqualTo(originalRoot.toHex());
        assertThat(response.replay()).isTrue();
        assertThat(response.currentRev()).isEqualTo(9);
        assertThat(response.currentRootHash()).isEqualTo(currentRoot.toHex());
        verify(store, never()).apply(any());
    }

    @Test
    void appliedResultPropagatesStoreReplayFlag() {
        findByIdemKeyReturnsNothing();
        directoryResolvesPrincipal();
        Sha256Digest root = ObjectDigest.emptyRoot();
        when(store.apply(any(ChangeCommand.class))).thenReturn(new ChangeResult(7, root, true));

        ChangeResponse response = service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, upsertRequest(upsertObject()),
                PRINCIPAL);

        assertThat(response.rev()).isEqualTo(7);
        assertThat(response.rootHash()).isEqualTo(root.toHex());
        assertThat(response.replay()).isTrue();
        assertThat(response.currentRev()).isEqualTo(7);
    }

    @Test
    void childBeforeParentInSameBatchPassesValidation() {
        findByIdemKeyReturnsNothing();
        directoryResolvesPrincipal();
        ObjectId folderId = ObjectId.newId();
        ObjectId operationId = ObjectId.newId();
        ObjectNode operation = operationObject(operationId, "GET", "/orders", null);
        operation.put("parentId", folderId.value());
        ObjectNode folder = folderObject(folderId, null, "orders");
        ChangeRequestDto request = new ChangeRequestDto(EXPECTED_REV, List.of(
                new ChangeItemDto(ChangeItemDto.OP_UPSERT, operation, null, null),
                new ChangeItemDto(ChangeItemDto.OP_UPSERT, folder, null, null)));
        when(store.apply(any(ChangeCommand.class)))
                .thenReturn(new ChangeResult(1, ObjectDigest.emptyRoot(), false));

        ChangeResponse response = service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, request, PRINCIPAL);

        assertThat(response.rev()).isEqualTo(1);
        verify(store).apply(any(ChangeCommand.class));
    }

    @Test
    void operationWithoutPathIsRejectedWithObjectIdAndFieldPath() {
        findByIdemKeyReturnsNothing();
        directoryResolvesPrincipal();
        ObjectId operationId = ObjectId.newId();
        ObjectNode operation = operationObject(operationId, "GET", "/orders", null);
        ((ObjectNode) operation.get("contract")).put("path", "orders");

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY,
                upsertRequest(operation), PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class, ex -> {
                    assertThat(ex.field()).isEqualTo("changes[0].object.contract.path");
                    assertThat(ex.getMessage()).contains(operationId.value());
                });
        verify(store, never()).apply(any());
    }

    @Test
    void duplicateSettingsIsRejected() {
        findByIdemKeyReturnsNothing();
        directoryResolvesPrincipal();
        ObjectId existingSettingsId = ObjectId.newId();
        ObjectNode existingSettings = settingsObject(existingSettingsId);
        when(store.loadAll(ObjectId.of(PROJECT_ID), ObjectId.of(LINE_ID)))
                .thenReturn(List.of(storedFrom(existingSettings)));
        ObjectNode newSettings = settingsObject(ObjectId.newId());

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY,
                upsertRequest(newSettings), PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class, ex -> {
                    assertThat(ex.field()).isEqualTo("changes[0].object.kind");
                    assertThat(ex.getMessage()).contains("settings");
                });
        verify(store, never()).apply(any());
    }

    @Test
    void deletingFolderStillReferencedByActiveObjectIsRejected() {
        findByIdemKeyReturnsNothing();
        directoryResolvesPrincipal();
        ObjectId folderId = ObjectId.newId();
        ObjectNode folder = folderObject(folderId, null, "orders");
        ObjectId operationId = ObjectId.newId();
        ObjectNode operation = operationObject(operationId, "GET", "/orders", null);
        operation.put("parentId", folderId.value());
        when(store.loadAll(ObjectId.of(PROJECT_ID), ObjectId.of(LINE_ID)))
                .thenReturn(List.of(storedFrom(folder), storedFrom(operation)));
        ChangeRequestDto request = new ChangeRequestDto(EXPECTED_REV,
                List.of(new ChangeItemDto(ChangeItemDto.OP_DELETE, null, folderId.value(), null)));

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, request, PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class, ex -> {
                    assertThat(ex.field()).isEqualTo("changes[0].id");
                    assertThat(ex.getMessage()).contains(folderId.value()).contains(operationId.value());
                });
        verify(store, never()).apply(any());
    }

    @Test
    void folderCycleIsRejected() {
        findByIdemKeyReturnsNothing();
        directoryResolvesPrincipal();
        ObjectId folderA = ObjectId.newId();
        ObjectId folderB = ObjectId.newId();
        ObjectNode a = folderObject(folderA, folderB, "a");
        ObjectNode b = folderObject(folderB, folderA, "b");
        ChangeRequestDto request = new ChangeRequestDto(EXPECTED_REV, List.of(
                new ChangeItemDto(ChangeItemDto.OP_UPSERT, a, null, null),
                new ChangeItemDto(ChangeItemDto.OP_UPSERT, b, null, null)));

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, request, PRINCIPAL))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.getMessage()).contains("成环"));
        verify(store, never()).apply(any());
    }

    private static ObjectNode folderObject(ObjectId id, ObjectId parentId, String name) {
        ObjectNode object = MAPPER.createObjectNode();
        object.put("irVersion", 1);
        object.put("id", id.value());
        object.put("kind", "folder");
        if (parentId == null) {
            object.putNull("parentId");
        } else {
            object.put("parentId", parentId.value());
        }
        object.put("orderKey", "0001");
        object.put("name", name);
        return object;
    }

    private static ObjectNode settingsObject(ObjectId id) {
        ObjectNode object = MAPPER.createObjectNode();
        object.put("irVersion", 1);
        object.put("id", id.value());
        object.put("kind", "settings");
        object.putNull("parentId");
        object.put("orderKey", "0000");
        object.put("title", "示例服务");
        return object;
    }

    @Test
    void objectDigestConflictFromStoreIsPropagatedWithoutRetry() {
        guardPresent();
        findByIdemKeyReturnsNothing();
        ObjectId id = ObjectId.newId();
        when(store.apply(any(ChangeCommand.class)))
                .thenThrow(new RevisionConflict(RevisionConflict.Reason.OBJECT_DIGEST_MISMATCH, id, -1));
        ObjectNode object = operationObject(id, "GET", "/orders/{id}", null);

        assertThatThrownBy(() -> service.submit(PROJECT_ID, LINE_ID, IDEMPOTENCY_KEY, upsertRequest(object),
                PRINCIPAL))
                .isInstanceOfSatisfying(RevisionConflict.class,
                        conflict -> assertThat(conflict.reason())
                                .isEqualTo(RevisionConflict.Reason.OBJECT_DIGEST_MISMATCH));
        verify(store, times(1)).apply(any(ChangeCommand.class));
    }
}
