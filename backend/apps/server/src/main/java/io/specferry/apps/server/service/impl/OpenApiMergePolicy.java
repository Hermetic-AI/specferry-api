package io.specferry.apps.server.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.apps.server.api.dto.ImportOpenApiResponse.FieldChange;
import io.specferry.apps.server.api.dto.ImportOpenApiResponse.PreviewConflict;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.revision.StoredObject;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** 回导只更新 OpenApiImporter 管理的契约字段。其余字段即使导入器不认识也原样保留。 */
final class OpenApiMergePolicy {
    private static final List<String> SETTINGS = List.of("title", "version", "openapiVersion",
            "servers", "security", "tags", "securitySchemes", "extensions");
    private static final List<String> CONTRACT = List.of("method", "path", "operationId", "security",
            "parameters", "requestBody", "responses");
    private static final Set<String> COMPATIBILITY_KEYS = Set.of("type", "$ref", "required", "nullable",
            "enum", "format", "oneOf", "anyOf", "allOf", "scheme", "in", "name", "method", "path",
            "operationId", "security");

    private OpenApiMergePolicy() {}

    static IrObject merge(StoredObject current, IrObject candidate, ObjectId proposedParent,
            List<FieldChange> changes) {
        ObjectNode merged = current.payload().deepCopy();
        switch (current.kind()) {
            case SETTINGS -> replaceFields(merged, candidate.payload(), SETTINGS);
            case SCHEMA -> replaceFields(merged, candidate.payload(), List.of("schema"));
            case OPERATION -> {
                ObjectNode contract = merged.get("contract") instanceof ObjectNode existing
                        ? existing : merged.putObject("contract");
                replaceFields(contract, candidate.payload().path("contract"), CONTRACT);
            }
            default -> { /* 目录按名称匹配，已有目录的属性由项目维护。 */ }
        }
        describe(current.payload(), merged, "", false, changes);
        if (!Objects.equals(current.parentId(), proposedParent)) {
            changes.add(new FieldChange("/parentId", "retained"));
        }
        if (!current.orderKey().equals(candidate.orderKey())) {
            changes.add(new FieldChange("/orderKey", "retained"));
        }
        return IrObject.of(current.kind(), current.id(), current.parentId(), current.orderKey(), merged);
    }

    private static void replaceFields(ObjectNode target, JsonNode source, List<String> fields) {
        for (String key : fields) {
            if (source.has(key)) {
                target.set(key, source.get(key).deepCopy());
            } else {
                target.remove(key);
            }
        }
    }

    /** 只核对确实引用原文档认证方案的操作。外部 secret 引用不在这里解析。 */
    static void checkAuthReferences(Collection<StoredObject> existing, StoredObject settings,
            IrObject proposed, List<PreviewConflict> conflicts) {
        JsonNode previous = settings.payload().path("securitySchemes");
        JsonNode next = proposed.payload().path("securitySchemes");
        if (previous.equals(next)) return;
        for (StoredObject object : existing) {
            if (object.kind() != ObjectKind.OPERATION) continue;
            String ref = object.payload().at("/execution/authRef").asText("");
            if (ref.isBlank() || !previous.has(ref)) continue;
            if (!next.has(ref) || List.of("type", "scheme", "in", "name", "$ref").stream()
                    .anyMatch(k -> !previous.path(ref).path(k).equals(next.path(ref).path(k)))) {
                conflicts.add(new PreviewConflict(object.id().value(), "AUTH_REF_INCOMPATIBLE",
                        "接口 " + object.id().value() + " 的 /execution/authRef 引用的认证方案将被删除或更改，"
                                + "请先调整执行引用或恢复文档中的认证方案"));
            }
        }
    }

    /** 比较最终写入值，只返回相对 IR 对象的 JSON Pointer，不在预览里复制值。 */
    private static void describe(JsonNode before, JsonNode after, String path, boolean sensitiveToChange,
            List<FieldChange> changes) {
        if (Objects.equals(before, after)) return;
        if (after == null) {
            changes.add(new FieldChange(path, "removed"));
        } else if (before == null) {
            changes.add(new FieldChange(path, sensitiveToChange ? "incompatible" : "updated"));
        } else if (before.isObject() && after.isObject()) {
            for (var entry : before.properties()) {
                String key = entry.getKey();
                describe(entry.getValue(), after.get(key), childPath(path, key),
                        sensitiveToChange || COMPATIBILITY_KEYS.contains(key), changes);
            }
            for (var entry : after.properties()) {
                String key = entry.getKey();
                if (!before.has(key)) {
                    describe(null, entry.getValue(), childPath(path, key),
                            sensitiveToChange || COMPATIBILITY_KEYS.contains(key), changes);
                }
            }
        } else if (before.isArray() && after.isArray()) {
            for (int i = 0; i < Math.max(before.size(), after.size()); i++) {
                describe(before.get(i), after.get(i), path + "/" + i, sensitiveToChange, changes);
            }
        } else {
            changes.add(new FieldChange(path, sensitiveToChange || before.getNodeType() != after.getNodeType()
                    ? "incompatible" : "updated"));
        }
    }

    private static String childPath(String path, String key) {
        return path + "/" + key.replace("~", "~0").replace("/", "~1");
    }
}
