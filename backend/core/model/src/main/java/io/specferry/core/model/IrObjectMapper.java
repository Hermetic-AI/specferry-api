package io.specferry.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Set;

/**
 * 「扁平 JSON ↔ {@link IrObject}」的映射。
 *
 * <p>文件与 API 中对象外层固定键（{@code irVersion/id/kind/parentId/orderKey}）与其余 payload 字段平铺在同一层
 * （docs/01 §2）；内存模型把 payload 分离承载，本类负责两种形态的转换与外层校验。
 */
public final class IrObjectMapper {

    /** 外层固定键，其余字段一律进入 payload。 */
    private static final Set<String> ENVELOPE_KEYS = Set.of("irVersion", "id", "kind", "parentId", "orderKey");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private IrObjectMapper() {
    }

    /** 解析扁平形态，外层字段非法时抛出 {@link InvalidIrException}。 */
    public static IrObject fromFlat(ObjectNode node) {
        if (node == null || !node.isObject()) {
            throw new InvalidIrException("object", "必须是 JSON 对象");
        }
        int irVersion = requireInt(node, "irVersion");
        if (irVersion != IrVersion.CURRENT) {
            throw new InvalidIrException("irVersion", "只接受 " + IrVersion.CURRENT);
        }
        ObjectId id = requireId(node, "id");
        ObjectKind kind = requireKind(node);
        ObjectId parentId = requireParent(node);
        if (!node.has("orderKey") || !node.get("orderKey").isTextual()) {
            throw new InvalidIrException("orderKey", "必须是非空字符串字段");
        }
        String orderKey = node.get("orderKey").textValue();

        ObjectNode payload = node.deepCopy();
        ENVELOPE_KEYS.forEach(payload::remove);
        return IrObject.of(kind, id, parentId, orderKey, payload);
    }

    private static int requireInt(ObjectNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isInt()) {
            throw new InvalidIrException(field, "必须是整数");
        }
        return value.intValue();
    }

    private static ObjectId requireId(ObjectNode node, String field) {
        if (!node.has(field) || !node.get(field).isTextual()) {
            throw new InvalidIrException(field, "必须是字符串");
        }
        try {
            return ObjectId.of(node.get(field).textValue());
        } catch (IllegalArgumentException e) {
            throw new InvalidIrException(field, e.getMessage());
        }
    }

    private static ObjectKind requireKind(ObjectNode node) {
        if (!node.has("kind") || !node.get("kind").isTextual()) {
            throw new InvalidIrException("kind", "必须是字符串");
        }
        try {
            return ObjectKind.fromCode(node.get("kind").textValue());
        } catch (IllegalArgumentException e) {
            throw new InvalidIrException("kind", e.getMessage());
        }
    }

    private static ObjectId requireParent(ObjectNode node) {
        JsonNode value = node.get("parentId");
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw new InvalidIrException("parentId", "必须是字符串或 null");
        }
        try {
            return ObjectId.of(value.textValue());
        } catch (IllegalArgumentException e) {
            throw new InvalidIrException("parentId", e.getMessage());
        }
    }
}
