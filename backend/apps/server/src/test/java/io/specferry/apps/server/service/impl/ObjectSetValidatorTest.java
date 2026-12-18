package io.specferry.apps.server.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.IrObjectMapper;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.StoredObject;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 最终对象集业务校验单元测试（P1-01）：父子/成环、删除仍被引用目录、settings 单例、
 * OPERATION 必填字段；批内父对象排在子对象之后应通过。
 */
class ObjectSetValidatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static IrObject operation(ObjectId id, ObjectId parentId, String method, String path) {
        ObjectNode flat = MAPPER.createObjectNode();
        flat.put("irVersion", 1);
        flat.put("id", id.value());
        flat.put("kind", "operation");
        if (parentId == null) {
            flat.putNull("parentId");
        } else {
            flat.put("parentId", parentId.value());
        }
        flat.put("orderKey", "a100");
        flat.put("protocol", "http");
        ObjectNode contract = flat.putObject("contract");
        if (method != null) {
            contract.put("method", method);
        }
        if (path != null) {
            contract.put("path", path);
        }
        return IrObjectMapper.fromFlat(flat);
    }

    private static IrObject folder(ObjectId id, ObjectId parentId, String name) {
        ObjectNode flat = MAPPER.createObjectNode();
        flat.put("irVersion", 1);
        flat.put("id", id.value());
        flat.put("kind", "folder");
        if (parentId == null) {
            flat.putNull("parentId");
        } else {
            flat.put("parentId", parentId.value());
        }
        flat.put("orderKey", "0001");
        flat.put("name", name);
        return IrObjectMapper.fromFlat(flat);
    }

    private static IrObject settings(ObjectId id) {
        ObjectNode flat = MAPPER.createObjectNode();
        flat.put("irVersion", 1);
        flat.put("id", id.value());
        flat.put("kind", "settings");
        flat.putNull("parentId");
        flat.put("orderKey", "0000");
        flat.put("title", "服务");
        return IrObjectMapper.fromFlat(flat);
    }

    private static IrObject model(ObjectId id, String name, String ref) {
        ObjectNode data = MAPPER.createObjectNode().put("name", name);
        ObjectNode schema = data.putObject("schema");
        if (ref != null) schema.putObject("items").put("$ref", "#/components/schemas/" + ref);
        return IrObject.of(io.specferry.core.model.ObjectKind.SCHEMA, id, null, "001", data);
    }

    @Test
    void protectsReferencedSchemasInFinalState() {
        ObjectId a = ObjectId.newId();
        ObjectId b = ObjectId.newId();
        var before = Map.of(a, stored(model(a, "A", null)), b, stored(model(b, "B", "A")));
        assertThatThrownBy(() -> ObjectSetValidator.validate(before, List.of(new ChangeOp.Delete(a, null))))
                .isInstanceOf(ChangeValidationException.class);
        assertThatThrownBy(() -> ObjectSetValidator.validate(before, List.of(
                new ChangeOp.Upsert(model(a, "C", null), null)))).isInstanceOf(ChangeValidationException.class);
        assertThatThrownBy(() -> ObjectSetValidator.validate(before, List.of(
                new ChangeOp.Upsert(model(b, "A", null), null)))).isInstanceOf(ChangeValidationException.class);
        ObjectSetValidator.validate(before, List.of(new ChangeOp.Upsert(model(a, "C", null), null),
                new ChangeOp.Upsert(model(b, "B", "C"), null)));
    }

    private static StoredObject stored(IrObject object) {
        return new StoredObject(object.id(), object.kind(), object.parentId(), object.orderKey(), object.payload());
    }

    private static Map<ObjectId, StoredObject> existing(StoredObject... objects) {
        Map<ObjectId, StoredObject> map = new LinkedHashMap<>();
        for (StoredObject object : objects) {
            map.put(object.id(), object);
        }
        return map;
    }

    @Test
    void parentAfterChildInBatchPasses() {
        ObjectId folderId = ObjectId.newId();
        ObjectId operationId = ObjectId.newId();
        List<ChangeOp> ops = List.of(
                new ChangeOp.Upsert(operation(operationId, folderId, "GET", "/orders"), null),
                new ChangeOp.Upsert(folder(folderId, null, "orders"), null));

        assertThatCode(() -> ObjectSetValidator.validate(Map.of(), ops)).doesNotThrowAnyException();
    }

    @Test
    void missingParentIsRejectedWithObjectIdAndField() {
        ObjectId operationId = ObjectId.newId();
        ObjectId missingParent = ObjectId.newId();
        List<ChangeOp> ops = List.of(new ChangeOp.Upsert(operation(operationId, missingParent, "GET", "/orders"), null));

        assertThatThrownBy(() -> ObjectSetValidator.validate(Map.of(), ops))
                .isInstanceOfSatisfying(ChangeValidationException.class, ex -> {
                    assertThat(ex.field()).isEqualTo("changes[0].object.parentId");
                    assertThat(ex.getMessage()).contains(operationId.value()).contains(missingParent.value());
                });
    }

    @Test
    void parentMustBeFolder() {
        ObjectId parentOperation = ObjectId.newId();
        ObjectId child = ObjectId.newId();
        List<ChangeOp> ops = List.of(
                new ChangeOp.Upsert(operation(parentOperation, null, "GET", "/orders"), null),
                new ChangeOp.Upsert(operation(child, parentOperation, "GET", "/orders/{id}"), null));

        assertThatThrownBy(() -> ObjectSetValidator.validate(Map.of(), ops))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.field()).isEqualTo("changes[1].object.parentId"));
    }

    @Test
    void cycleIsRejected() {
        ObjectId a = ObjectId.newId();
        ObjectId b = ObjectId.newId();
        List<ChangeOp> ops = List.of(
                new ChangeOp.Upsert(folder(a, b, "a"), null),
                new ChangeOp.Upsert(folder(b, a, "b"), null));

        assertThatThrownBy(() -> ObjectSetValidator.validate(Map.of(), ops))
                .isInstanceOfSatisfying(ChangeValidationException.class,
                        ex -> assertThat(ex.getMessage()).contains("成环"));
    }

    @Test
    void deletingReferencedFolderIsRejected() {
        ObjectId folderId = ObjectId.newId();
        ObjectId operationId = ObjectId.newId();
        IrObject folder = folder(folderId, null, "orders");
        IrObject operation = operation(operationId, folderId, "GET", "/orders");
        List<ChangeOp> ops = List.of(new ChangeOp.Delete(folderId, null));

        assertThatThrownBy(() -> ObjectSetValidator.validate(existing(stored(folder), stored(operation)), ops))
                .isInstanceOfSatisfying(ChangeValidationException.class, ex -> {
                    assertThat(ex.field()).isEqualTo("changes[0].id");
                    assertThat(ex.getMessage()).contains(folderId.value()).contains(operationId.value());
                });
    }

    @Test
    void deletingFolderTogetherWithChildPasses() {
        ObjectId folderId = ObjectId.newId();
        ObjectId operationId = ObjectId.newId();
        IrObject folder = folder(folderId, null, "orders");
        IrObject operation = operation(operationId, folderId, "GET", "/orders");
        List<ChangeOp> ops = List.of(
                new ChangeOp.Delete(operationId, null),
                new ChangeOp.Delete(folderId, null));

        assertThatCode(() -> ObjectSetValidator.validate(existing(stored(folder), stored(operation)), ops))
                .doesNotThrowAnyException();
    }

    @Test
    void duplicateSettingsIsRejected() {
        ObjectId existingId = ObjectId.newId();
        ObjectId newId = ObjectId.newId();
        List<ChangeOp> ops = List.of(new ChangeOp.Upsert(settings(newId), null));

        assertThatThrownBy(() -> ObjectSetValidator.validate(existing(stored(settings(existingId))), ops))
                .isInstanceOfSatisfying(ChangeValidationException.class, ex -> {
                    assertThat(ex.field()).isEqualTo("changes[0].object.kind");
                    assertThat(ex.getMessage()).contains("settings");
                });
    }

    @Test
    void operationRequiresMethodAndSlashPath() {
        ObjectId missingMethod = ObjectId.newId();
        assertThatThrownBy(() -> ObjectSetValidator.validate(Map.of(),
                List.of(new ChangeOp.Upsert(operation(missingMethod, null, null, "/orders"), null))))
                .isInstanceOfSatisfying(ChangeValidationException.class, ex -> {
                    assertThat(ex.field()).isEqualTo("changes[0].object.contract.method");
                    assertThat(ex.getMessage()).contains(missingMethod.value());
                });

        ObjectId badPath = ObjectId.newId();
        assertThatThrownBy(() -> ObjectSetValidator.validate(Map.of(),
                List.of(new ChangeOp.Upsert(operation(badPath, null, "GET", "orders"), null))))
                .isInstanceOfSatisfying(ChangeValidationException.class, ex -> {
                    assertThat(ex.field()).isEqualTo("changes[0].object.contract.path");
                    assertThat(ex.getMessage()).contains(badPath.value());
                });
    }

    @Test
    void operationWithoutFolderStillPasses() {
        ObjectId operationId = ObjectId.newId();
        assertThatCode(() -> ObjectSetValidator.validate(Map.of(),
                List.of(new ChangeOp.Upsert(operation(operationId, null, "GET", "/orders"), null))))
                .doesNotThrowAnyException();
    }
}
