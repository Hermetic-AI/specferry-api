package io.specferry.apps.server.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.StoredObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 提交前业务校验（P1-01）：按「整批操作后的最终活动对象集」校验跨对象约束。
 *
 * <p>校验项：parentId 必须指向存在且 kind=FOLDER 的对象、父子关系不能成环、不能删除仍被其他
 * 活动对象引用的目录、SETTINGS 至多一个、OPERATION 的 contract.method 非空且 contract.path
 * 以 "/" 开头。批内父对象排在子对象之后也能通过（基于最终集合而非操作顺序校验）。
 *
 * <p>校验失败抛 {@link ChangeValidationException}，字段路径带对象 ID 与字段位置。
 */
public final class ObjectSetValidator {

    private ObjectSetValidator() {
    }

    /**
     * 校验一批操作作用于既有对象后的最终活动对象集。
     *
     * @param existing 当前活动对象（id → 存储读模型）
     * @param ops      本次操作列表（Upsert / Delete）
     * @throws ChangeValidationException 最终对象集违反业务约束
     */
    public static void validate(Map<ObjectId, StoredObject> existing, List<ChangeOp> ops) {
        Map<ObjectId, StoredObject> finalObjects = new LinkedHashMap<>();
        if (existing != null) {
            finalObjects.putAll(existing);
        }
        Map<ObjectId, String> opFields = new HashMap<>();
        Set<ObjectId> deletedFolderIds = new HashSet<>();
        List<ChangeOp> safeOps = ops == null ? List.of() : ops;
        for (int i = 0; i < safeOps.size(); i++) {
            ChangeOp op = safeOps.get(i);
            if (op instanceof ChangeOp.Upsert upsert) {
                IrObject object = upsert.object();
                finalObjects.put(object.id(), new StoredObject(object.id(), object.kind(),
                        object.parentId(), object.orderKey(), object.payload()));
                opFields.put(object.id(), "changes[" + i + "].object");
            } else if (op instanceof ChangeOp.Delete delete) {
                StoredObject removed = finalObjects.remove(delete.objectId());
                opFields.put(delete.objectId(), "changes[" + i + "]");
                if (removed != null && removed.kind() == ObjectKind.FOLDER) {
                    deletedFolderIds.add(delete.objectId());
                }
            }
        }

        validateSchemaChanges(existing == null ? Map.of() : existing, finalObjects, opFields);
        validateSingleSettings(finalObjects, opFields);
        validateParents(finalObjects, deletedFolderIds, opFields);
        validateNoCycles(finalObjects, opFields);
        validateOperations(finalObjects, opFields);
    }

    /** 校验本次提交涉及的模型名称，以及旧名称是否仍被引用。 */
    private static void validateSchemaChanges(Map<ObjectId, StoredObject> before,
            Map<ObjectId, StoredObject> after, Map<ObjectId, String> changes) {
        Set<String> removed = new HashSet<>();
        Set<String> names = new HashSet<>();
        for (ObjectId id : changes.keySet()) {
            StoredObject old = before.get(id);
            StoredObject next = after.get(id);
            if (old != null && old.kind() == ObjectKind.SCHEMA) {
                String name = old.payload().path("name").asText();
                if (next == null || next.kind() != ObjectKind.SCHEMA
                        || !name.equals(next.payload().path("name").asText())) {
                    removed.add(name);
                }
            }
            if (next != null && next.kind() == ObjectKind.SCHEMA) {
                String name = next.payload().path("name").asText();
                if (name.isBlank()) {
                    throw new ChangeValidationException(fieldOf(id, changes, "name"), "模型名称不能为空");
                }
                names.add(name);
            }
        }
        if (names.isEmpty() && removed.isEmpty()) return;
        Set<String> seen = new HashSet<>();
        for (StoredObject obj : after.values()) {
            if (obj.kind() == ObjectKind.SCHEMA) {
                String name = obj.payload().path("name").asText();
                if (names.contains(name) && !seen.add(name)) {
                    throw new ChangeValidationException(fieldOf(obj.id(), changes, "name"), "模型名称重复 " + name);
                }
            }
            if (!removed.isEmpty() && (obj.kind() == ObjectKind.SCHEMA || obj.kind() == ObjectKind.OPERATION)) {
                checkReferences(obj.payload().path(obj.kind() == ObjectKind.SCHEMA ? "schema" : "contract"),
                        removed, obj.id(), changes);
            }
        }
    }

    private static void checkReferences(JsonNode node, Set<String> removed, ObjectId id,
            Map<ObjectId, String> changes) {
        String prefix = "#/components/schemas/";
        if (node.isObject()) {
            String ref = node.path("$ref").asText();
            if (ref.startsWith(prefix)) {
                String name = ref.substring(prefix.length()).split("/", 2)[0];
                if (removed.contains(name)) {
                    throw new ChangeValidationException(fieldOf(id, changes, "$ref"),
                            "对象 " + id.value() + " 仍引用模型 " + name);
                }
            }
        }
        for (JsonNode child : node) checkReferences(child, removed, id, changes);
    }

    /** SETTINGS 至多一个。 */
    private static void validateSingleSettings(Map<ObjectId, StoredObject> finalObjects,
            Map<ObjectId, String> opFields) {
        List<StoredObject> settings = new ArrayList<>();
        for (StoredObject object : finalObjects.values()) {
            if (object.kind() == ObjectKind.SETTINGS) {
                settings.add(object);
            }
        }
        if (settings.size() > 1) {
            StoredObject duplicate = settings.get(1);
            throw new ChangeValidationException(fieldOf(duplicate.id(), opFields, "kind"),
                    "对象 " + duplicate.id().value() + " 使 settings 超过单例上限（发现 "
                            + settings.size() + " 个 settings 对象）");
        }
    }

    /** parentId 非空时父对象必须存在且为 FOLDER；被删除目录仍被引用时拒绝。 */
    private static void validateParents(Map<ObjectId, StoredObject> finalObjects,
            Set<ObjectId> deletedFolderIds, Map<ObjectId, String> opFields) {
        for (StoredObject object : finalObjects.values()) {
            ObjectId parentId = object.parentId();
            if (parentId == null) {
                continue;
            }
            StoredObject parent = finalObjects.get(parentId);
            if (parent == null) {
                if (deletedFolderIds.contains(parentId)) {
                    throw new ChangeValidationException(fieldOf(parentId, opFields, "id"),
                            "目录 " + parentId.value() + " 仍被对象 " + object.id().value() + " 引用，不能删除");
                }
                throw new ChangeValidationException(fieldOf(object.id(), opFields, "parentId"),
                        "对象 " + object.id().value() + " 的 parentId 指向不存在的对象 " + parentId.value());
            }
            if (parent.kind() != ObjectKind.FOLDER) {
                throw new ChangeValidationException(fieldOf(object.id(), opFields, "parentId"),
                        "对象 " + object.id().value() + " 的 parentId 指向的对象 " + parentId.value()
                                + " 不是目录（kind=" + parent.kind().code() + "）");
            }
        }
    }

    /** 父子链不能成环。 */
    private static void validateNoCycles(Map<ObjectId, StoredObject> finalObjects,
            Map<ObjectId, String> opFields) {
        for (StoredObject object : finalObjects.values()) {
            Set<ObjectId> path = new LinkedHashSet<>();
            StoredObject cursor = object;
            while (cursor != null) {
                if (!path.add(cursor.id())) {
                    throw new ChangeValidationException(fieldOf(cursor.id(), opFields, "parentId"),
                            "对象 " + cursor.id().value() + " 的父子关系成环");
                }
                ObjectId parentId = cursor.parentId();
                cursor = parentId == null ? null : finalObjects.get(parentId);
            }
        }
    }

    /** OPERATION 必须携带非空 contract.method 与以 / 开头的 contract.path。 */
    private static void validateOperations(Map<ObjectId, StoredObject> finalObjects,
            Map<ObjectId, String> opFields) {
        for (StoredObject object : finalObjects.values()) {
            if (object.kind() != ObjectKind.OPERATION) {
                continue;
            }
            JsonNode contract = object.payload().get("contract");
            JsonNode method = contract == null || !contract.isObject() ? null : contract.get("method");
            if (method == null || !method.isTextual() || method.textValue().isBlank()) {
                throw new ChangeValidationException(fieldOf(object.id(), opFields, "contract.method"),
                        "operation " + object.id().value() + " 缺少 contract.method 字段");
            }
            JsonNode path = contract.get("path");
            if (path == null || !path.isTextual() || !path.textValue().startsWith("/")) {
                throw new ChangeValidationException(fieldOf(object.id(), opFields, "contract.path"),
                        "operation " + object.id().value() + " 的 contract.path 必须是以 / 开头的字符串");
            }
        }
    }

    /** 错误字段路径：有本次操作时定位到 changes[i] 下的具体字段，否则定位到既有对象。 */
    private static String fieldOf(ObjectId objectId, Map<ObjectId, String> opFields, String subField) {
        String prefix = opFields.get(objectId);
        return prefix != null ? prefix + "." + subField : "existing[" + objectId.value() + "]." + subField;
    }
}
