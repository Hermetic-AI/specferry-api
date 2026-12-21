package io.specferry.tooling.formats;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.ObjectId;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * OpenAPI → IR 的解码（docs/03 §3 decode + normalize + validate 的 P0 落地）。
 *
 * <p>映射规则：
 * <ul>
 *   <li>{@code info.title} → 单例 settings 对象（orderKey 固定 "0000"），payload 携带
 *       title/openapiVersion/version；{@code servers}/{@code security}/全局 {@code tags}/
 *       {@code components.securitySchemes} 原样并入 settings payload；未知顶层字段并入
 *       payload 的 extensions 子节点（docs/01「未知扩展按命名空间原样透传」）；</li>
 *   <li>{@code paths} 的 8 个 HTTP 方法各生成一个 operation 对象（protocol=http），
 *       contract 存 method/path/parameters/requestBody/responses，manual 存
 *       summary/description，provenance 记来源与稳定键；pathItem 级 parameters 向下合并进
 *       每个 operation；</li>
 *   <li>operation 的 {@code tags[0]} → folder 对象，operation 的 parentId 指向它；
 *       无 tag 的 operation parentId=null（P0 不引入隐式根目录，保持对象清单简洁）；</li>
 *   <li>{@code components.schemas} → schema 对象，payload={name, schema 原样子树}，保留方言；</li>
 *   <li>对象 id 用 {@link ObjectId#newId()}；orderKey 用同一计数器按
 *       settings("0000") → folder 按名序 → operation 按 path+method 字典序 →
 *       schema 按名字典序，从 "0001" 起四位补零递增（&gt;9999 个对象时位数自然变长）。同一
 *       文档两次导入 ID 不同、orderKey 序列相同。</li>
 * </ul>
 *
 * <p>损失规则：webhooks、不支持递交的 components 子段、pathItem $ref 与 pathItem 级
 * 说明字段、operation 级未表达字段（deprecated/callbacks、tags[1..]）、
 * 外链 $ref、info 附加字段、缺失 info.version —— 全部记 warning，不阻断。
 * 结构性错误（无法解析、根非对象、缺 openapi/版本非 3.x、缺 info.title、缺 paths）抛
 * {@link OpenApiParseException}。
 */
public final class OpenApiImporter {

    /** OpenAPI pathItem 上可解码为 operation 的 HTTP 方法键。 */
    private static final Set<String> HTTP_METHOD_KEYS = Set.of("get", "put", "post", "delete", "options", "head", "patch", "trace");

    /** 已被解码处理的顶层键；其余并入 settings payload 的 extensions。 */
    private static final Set<String> KNOWN_TOP_LEVEL_KEYS = Set.of("openapi", "info", "paths", "components", "servers", "security", "tags", "webhooks");

    /** 已被解码处理的 operation 键；其余记损失。 */
    private static final Set<String> KNOWN_OPERATION_KEYS = Set.of("tags", "summary", "description", "parameters",
            "requestBody", "responses", "operationId", "security");

    private static final Set<String> KNOWN_INFO_KEYS = Set.of("title", "version");

    /** settings 的 orderKey 固定值，供导出方与调用方对照。 */
    public static final String SETTINGS_ORDER_KEY = "0000";

    private static final int ORDER_KEY_WIDTH = 4;
    private static final String PROTOCOL_HTTP = "http";
    private static final String PROVENANCE_SOURCE = "openapi";
    private static final String REF_FIELD = "$ref";
    private static final String LOCAL_REF_PREFIX = "#";
    private static final String DEFAULT_INFO_VERSION = "1.0.0";

    // 损失原因码（导入侧）
    private static final String REASON_INFO_FIELDS_DROPPED = "INFO_FIELDS_DROPPED";
    private static final String REASON_INFO_VERSION_MISSING = "INFO_VERSION_MISSING";
    private static final String REASON_WEBHOOKS_UNSUPPORTED = "WEBHOOKS_UNSUPPORTED";
    private static final String REASON_COMPONENT_SECTION_UNSUPPORTED = "COMPONENT_SECTION_UNSUPPORTED";
    private static final String REASON_PATH_ITEM_REF_UNSUPPORTED = "PATH_ITEM_REF_UNSUPPORTED";
    private static final String REASON_PATH_ITEM_FIELDS_DROPPED = "PATH_ITEM_FIELDS_DROPPED";
    private static final String REASON_OPERATION_FIELDS_DROPPED = "OPERATION_FIELDS_DROPPED";
    private static final String REASON_EXTERNAL_REF = "EXTERNAL_REF";

    private OpenApiImporter() {
    }

    /** 解码入口，见类说明。 */
    public static OpenApiImport decode(byte[] bytes) {
        JsonNode root = OpenApiCodec.parseDocument(bytes);
        if (!root.isObject()) {
            throw new OpenApiParseException("/", "文档根必须是 JSON 对象，实际是 " + root.getNodeType());
        }
        String openapiVersion = requireTopLevelText(root, "openapi");
        if (!openapiVersion.startsWith("3")) {
            throw new OpenApiParseException("/openapi", "仅支持 OpenAPI " + OpenApiCodec.SUPPORTED_VERSION_RANGE + "，实际版本: " + openapiVersion);
        }
        requireInfoTitle(root);
        JsonNode paths = root.get("paths");
        if (paths == null || paths.isNull()) {
            throw new OpenApiParseException("/paths", "缺少 paths 字段（OpenAPI 3.x 必需；空文档请写 paths: {}）");
        }
        if (!paths.isObject()) {
            throw new OpenApiParseException("/paths", "paths 必须是对象");
        }

        List<ImportLoss> losses = new ArrayList<>();
        JsonNode webhooks = root.get("webhooks");
        if (webhooks != null && !webhooks.isNull() && webhooks.size() > 0) {
            losses.add(ImportLoss.warning(null, pointer("webhooks"), REASON_WEBHOOKS_UNSUPPORTED,
                    "webhooks 段不在 P0 转换范围（仅 paths 进入 IR）；如需保留请暂存原始文档"));
        }
        ObjectId settingsId = ObjectId.newId();
        IrObject settings = IrObject.of(ObjectKind.SETTINGS, settingsId, null,
                SETTINGS_ORDER_KEY, buildSettingsPayload(root, openapiVersion, settingsId, losses));

        Map<String, ObjectId> folderIds = new LinkedHashMap<>();
        List<OperationDraft> operations = new ArrayList<>();
        Map<String, JsonNode> schemaNodes = new TreeMap<>();
        readPaths(root, losses, folderIds, operations);
        readSchemas(root.get("components"), losses, schemaNodes);

        return assemble(settings, folderIds, operations, schemaNodes, losses);
    }

    // ------------------------------------------------------------------
    // settings
    // ------------------------------------------------------------------

    private static ObjectNode buildSettingsPayload(JsonNode root, String openapiVersion, ObjectId settingsId, List<ImportLoss> losses) {
        JsonNode info = root.get("info");
        ObjectNode payload = OpenApiCodec.JSON_MAPPER.createObjectNode();
        payload.put("title", info.get("title").textValue());
        payload.put("openapiVersion", openapiVersion);

        JsonNode version = info.get("version");
        if (version != null && version.isTextual() && !version.textValue().isBlank()) {
            payload.put("version", version.textValue());
        } else {
            losses.add(ImportLoss.warning(settingsId.value(), pointer("info", "version"),
                    REASON_INFO_VERSION_MISSING, "导出时按 " + DEFAULT_INFO_VERSION + " 补齐 info.version"));
            payload.put("version", DEFAULT_INFO_VERSION);
        }

        List<String> droppedInfo = new ArrayList<>();
        for (Map.Entry<String, JsonNode> entry : ((ObjectNode) info).properties()) {
            if (!KNOWN_INFO_KEYS.contains(entry.getKey())) {
                droppedInfo.add(entry.getKey());
            }
        }
        if (!droppedInfo.isEmpty()) {
            losses.add(ImportLoss.warning(settingsId.value(), pointer("info"), REASON_INFO_FIELDS_DROPPED,
                    "info 附加字段未进入 P0 IR: " + String.join(", ", droppedInfo) + "；如需保留请改写为 x- 扩展或文档对象"));
        }

        copyIfPresent(root.get("servers"), payload, "servers");
        copyIfPresent(root.get("security"), payload, "security");
        copyIfPresent(root.get("tags"), payload, "tags");

        JsonNode components = root.get("components");
        if (components != null && components.isObject()) {
            JsonNode schemes = components.get("securitySchemes");
            if (schemes != null && !schemes.isNull()) {
                payload.set("securitySchemes", schemes.deepCopy());
            }
        }
        collectExtensions(root, payload);
        return payload;
    }

    /** 全局段原样并入 settings payload；显式 null 视为缺省。 */
    private static void copyIfPresent(JsonNode source, ObjectNode payload, String targetField) {
        if (source != null && !source.isNull()) {
            payload.set(targetField, source.deepCopy());
        }
    }

    /** 未知顶层字段按字典序并入 extensions 子节点，原样透传。 */
    private static void collectExtensions(JsonNode root, ObjectNode payload) {
        Set<String> unknown = new TreeSet<>();
        for (Map.Entry<String, JsonNode> entry : ((ObjectNode) root).properties()) {
            if (!KNOWN_TOP_LEVEL_KEYS.contains(entry.getKey())) {
                unknown.add(entry.getKey());
            }
        }
        if (unknown.isEmpty()) {
            return;
        }
        ObjectNode extensions = payload.putObject("extensions");
        for (String key : unknown) {
            extensions.set(key, root.get(key).deepCopy());
        }
    }

    // ------------------------------------------------------------------
    // paths → folder + operation
    // ------------------------------------------------------------------

    private static void readPaths(JsonNode root, List<ImportLoss> losses, Map<String, ObjectId> folderIds, List<OperationDraft> operations) {
        JsonNode paths = root.get("paths");
        Map<String, JsonNode> sortedPaths = new TreeMap<>();
        for (Map.Entry<String, JsonNode> entry : ((ObjectNode) paths).properties()) {
            sortedPaths.put(entry.getKey(), entry.getValue());
        }

        for (Map.Entry<String, JsonNode> entry : sortedPaths.entrySet()) {
            String path = entry.getKey();
            JsonNode pathItem = entry.getValue();
            String basePointer = pointer("paths", path);
            if (!pathItem.isObject()) {
                losses.add(ImportLoss.warning(null, basePointer, REASON_PATH_ITEM_FIELDS_DROPPED,
                        "pathItem 不是对象，整条路径未导入"));
                continue;
            }
            if (pathItem.has(REF_FIELD)) {
                losses.add(ImportLoss.warning(null, basePointer, REASON_PATH_ITEM_REF_UNSUPPORTED,
                        "pathItem $ref 不在 P0 引用解析范围，该路径未导入"));
                continue;
            }
            JsonNode pathItemParameters = pathItem.get("parameters");
            List<String> droppedPathItemFields = new ArrayList<>();
            for (Map.Entry<String, JsonNode> field : ((ObjectNode) pathItem).properties()) {
                String key = field.getKey();
                if (!HTTP_METHOD_KEYS.contains(key) && !"parameters".equals(key) && !REF_FIELD.equals(key)) {
                    droppedPathItemFields.add(key);
                }
            }
            if (!droppedPathItemFields.isEmpty()) {
                losses.add(ImportLoss.warning(null, basePointer, REASON_PATH_ITEM_FIELDS_DROPPED,
                        "pathItem 级字段未进入 P0 IR: " + String.join(", ", droppedPathItemFields)
                                + "；parameters 已向下合并进各 operation"));
            }
            for (String method : new TreeSet<>(HTTP_METHOD_KEYS)) {
                JsonNode operation = pathItem.get(method);
                if (operation == null || operation.isNull()) {
                    continue;
                }
                if (!operation.isObject()) {
                    losses.add(ImportLoss.warning(null, basePointer + "/" + method,
                            REASON_OPERATION_FIELDS_DROPPED, "operation 不是对象，该方法未导入"));
                    continue;
                }
                operations.add(buildOperation(root, operation, path, method, pathItemParameters, basePointer, folderIds, losses));
            }
        }
    }

    private static OperationDraft buildOperation(JsonNode root, JsonNode operation, String path, String method, JsonNode pathItemParameters,
                                                 String basePointer, Map<String, ObjectId> folderIds, List<ImportLoss> losses) {
        String methodKey = method.toLowerCase(Locale.ROOT);
        String methodUpper = method.toUpperCase(Locale.ROOT);
        String operationPointer = basePointer + "/" + methodKey;

        ObjectId parentId = resolveFolder(operation, folderIds);

        ObjectNode contract = OpenApiCodec.JSON_MAPPER.createObjectNode();
        contract.put("method", methodUpper);
        contract.put("path", path);
        copyIfPresent(operation.get("operationId"), contract, "operationId");
        copyIfPresent(operation.get("security"), contract, "security");
        JsonNode operationParameters = operation.get("parameters");
        JsonNode mergedParameters = mergeParameters(root, pathItemParameters, operationParameters, operationPointer, losses);
        if (mergedParameters != null) {
            contract.set("parameters", mergedParameters);
        }
        if (operation.hasNonNull("requestBody")) {
            contract.set("requestBody", component(root, operation.get("requestBody"), "requestBodies",
                    operationPointer + "/requestBody", losses));
        }
        if (operation.path("responses").isObject()) {
            ObjectNode responses = contract.putObject("responses");
            for (var entry : operation.get("responses").properties()) {
                responses.set(entry.getKey(), component(root, entry.getValue(), "responses",
                        operationPointer + pointer("responses", entry.getKey()), losses));
            }
        }

        ObjectNode manual = null;
        JsonNode summary = operation.get("summary");
        JsonNode description = operation.get("description");
        if (summary != null && summary.isTextual()) {
            manual = OpenApiCodec.JSON_MAPPER.createObjectNode();
            manual.put("summary", summary.textValue());
        }
        if (description != null && description.isTextual()) {
            if (manual == null) {
                manual = OpenApiCodec.JSON_MAPPER.createObjectNode();
            }
            manual.put("description", description.textValue());
        }

        ObjectNode payload = OpenApiCodec.JSON_MAPPER.createObjectNode();
        payload.put("protocol", PROTOCOL_HTTP);
        payload.set("contract", contract);
        if (manual != null) {
            payload.set("manual", manual);
        }
        ObjectNode provenance = payload.putObject("provenance");
        provenance.put("source", PROVENANCE_SOURCE);
        provenance.put("key", methodUpper + " " + path);

        reportDroppedOperationFields(operation, operationPointer, losses);
        return new OperationDraft(ObjectId.newId(), parentId, payload, path, methodKey);
    }

    /** tags[0] → folder；缺省、空串或非字符串一律视为无 tag（parentId=null）。 */
    private static ObjectId resolveFolder(JsonNode operation, Map<String, ObjectId> folderIds) {
        JsonNode tags = operation.get("tags");
        if (tags == null || !tags.isArray() || tags.isEmpty() || !tags.get(0).isTextual() || tags.get(0).textValue().isBlank()) {
            return null;
        }
        String tag = tags.get(0).textValue();
        return folderIds.computeIfAbsent(tag, key -> ObjectId.newId());
    }

    /** 只内联指定类别的本地引用，schema 仍按模型独立保存。 */
    private static JsonNode component(JsonNode root, JsonNode source, String section,
                                      String path, List<ImportLoss> losses) {
        JsonNode node = source;
        Set<String> visited = new TreeSet<>();
        while (node.path(REF_FIELD).isTextual()) {
            String ref = node.get(REF_FIELD).textValue();
            if (!ref.startsWith("#/components/" + section + "/") || !visited.add(ref)
                    || visited.size() > OpenApiCodec.MAX_NESTING_DEPTH || !root.at(ref.substring(1)).isObject()) {
                losses.add(ImportLoss.blocked(null, path + "/$ref", "UNRESOLVED_REF",
                        "无法解析引用 " + ref + "，请补齐或内联后重试"));
                return source.deepCopy();
            }
            node = root.at(ref.substring(1));
        }
        return node.deepCopy();
    }

    /** 按 in 与 name 合并，操作级定义覆盖同名的路径级参数。 */
    private static JsonNode mergeParameters(JsonNode root, JsonNode pathLevel, JsonNode opLevel,
                                            String path, List<ImportLoss> losses) {
        Map<String, JsonNode> merged = new LinkedHashMap<>();
        boolean present = false;
        for (JsonNode level : new JsonNode[]{pathLevel, opLevel}) {
            if (level == null || !level.isArray()) continue;
            present = true;
            for (int i = 0; i < level.size(); i++) {
                JsonNode p = component(root, level.get(i), "parameters", path + "/parameters/" + i, losses);
                String key = p.has("name") && p.has("in")
                        ? p.path("in").asText() + ":" + p.path("name").asText() : "#" + merged.size();
                merged.put(key, p);
            }
        }
        return present ? OpenApiCodec.JSON_MAPPER.createArrayNode().addAll(merged.values()) : null;
    }

    private static void reportDroppedOperationFields(JsonNode operation, String operationPointer, List<ImportLoss> losses) {
        List<String> dropped = new ArrayList<>();
        for (Map.Entry<String, JsonNode> entry : ((ObjectNode) operation).properties()) {
            if (!KNOWN_OPERATION_KEYS.contains(entry.getKey())) {
                dropped.add(entry.getKey());
            }
        }
        JsonNode tags = operation.get("tags");
        if (tags != null && tags.isArray() && tags.size() > 1) {
            dropped.add("tags[1..]");
        }
        if (!dropped.isEmpty()) {
            losses.add(ImportLoss.warning(null, operationPointer, REASON_OPERATION_FIELDS_DROPPED,
                    "operation 级字段未进入 P0 IR: " + String.join(", ", dropped)));
        }
    }

    // ------------------------------------------------------------------
    // components.schemas
    // ------------------------------------------------------------------

    private static void readSchemas(JsonNode components, List<ImportLoss> losses, Map<String, JsonNode> schemaNodes) {
        if (components == null || !components.isObject()) {
            return;
        }
        JsonNode schemas = components.get("schemas");
        if (schemas != null && schemas.isObject()) {
            for (Map.Entry<String, JsonNode> entry : ((ObjectNode) schemas).properties()) {
                schemaNodes.put(entry.getKey(), entry.getValue());
            }
            schemaNodes.forEach((name, schema) -> reportExternalRefs(schema, pointer("components", "schemas", name), losses));
        }
        for (Map.Entry<String, JsonNode> entry : ((ObjectNode) components).properties()) {
            String section = entry.getKey();
            if ("schemas".equals(section) || "securitySchemes".equals(section)) {
                continue;
            }
            boolean inlined = Set.of("parameters", "responses", "requestBodies").contains(section);
            losses.add(ImportLoss.warning(null, pointer("components", section), REASON_COMPONENT_SECTION_UNSUPPORTED,
                    "components." + section + (inlined
                            ? " 中直接引用的定义按接口展开，组件名称和未引用的定义不保留"
                            : " 段不在 P0 IR 子集，未导入；如需保留请先展开到 paths/schemas")));
        }
    }

    /** 递归扫描 schema 子树，外链 $ref（非 # 开头）逐条记 warning，指针定位到 $ref 字段。 */
    private static void reportExternalRefs(JsonNode node, String pointer, List<ImportLoss> losses) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            JsonNode ref = node.get(REF_FIELD);
            if (ref != null && ref.isTextual() && !ref.textValue().startsWith(LOCAL_REF_PREFIX)) {
                losses.add(ImportLoss.warning(null, pointer + "/" + REF_FIELD, REASON_EXTERNAL_REF,
                        "外链 $ref（" + ref.textValue() + "）不随导入解析；请先内联或改用包内相对引用"));
            }
            for (Map.Entry<String, JsonNode> entry : ((ObjectNode) node).properties()) {
                reportExternalRefs(entry.getValue(), pointer + "/" + escapeToken(entry.getKey()), losses);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                reportExternalRefs(node.get(i), pointer + "/" + i, losses);
            }
        }
    }

    // ------------------------------------------------------------------
    // 装配：orderKey 分配 + 结果组装
    // ------------------------------------------------------------------

    private static OpenApiImport assemble(IrObject settings, Map<String, ObjectId> folderIds,
                                          List<OperationDraft> operations, Map<String, JsonNode> schemaNodes,
                                          List<ImportLoss> losses) {
        List<IrObject> objects = new ArrayList<>();
        objects.add(settings);

        int sequence = 1;
        Map<ObjectId, String> folderNames = new LinkedHashMap<>();
        for (String name : new TreeSet<>(folderIds.keySet())) {
            ObjectId id = folderIds.get(name);
            ObjectNode payload = OpenApiCodec.JSON_MAPPER.createObjectNode().put("name", name);
            objects.add(IrObject.of(ObjectKind.FOLDER, id, null, nextOrderKey(sequence++), payload));
            folderNames.put(id, name);
        }

        List<OperationDraft> sortedOperations = new ArrayList<>(operations);
        sortedOperations.sort(Comparator.comparing(OperationDraft::path).thenComparing(OperationDraft::method));
        for (OperationDraft draft : sortedOperations) {
            objects.add(IrObject.of(ObjectKind.OPERATION, draft.id(), draft.parentId(), nextOrderKey(sequence++), draft.payload()));
        }

        int schemaCount = 0;
        for (String name : schemaNodes.keySet()) {
            ObjectNode payload = OpenApiCodec.JSON_MAPPER.createObjectNode();
            payload.put("name", name);
            payload.set("schema", schemaNodes.get(name).deepCopy());
            objects.add(IrObject.of(ObjectKind.SCHEMA, ObjectId.newId(), null, nextOrderKey(sequence++), payload));
            schemaCount++;
        }

        return new OpenApiImport(objects, losses, folderNames.size(), sortedOperations.size(), schemaCount, true);
    }

    private static String nextOrderKey(int sequence) {
        return ("%0" + ORDER_KEY_WIDTH + "d").formatted(sequence);
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private static String requireTopLevelText(JsonNode root, String field) {
        JsonNode value = root.get(field);
        if (value == null || !value.isTextual() || value.textValue().isBlank()) {
            throw new OpenApiParseException(pointer(field), "缺少 " + field + " 字段且必须是非空字符串（OpenAPI 3.x 必需）");
        }
        return value.textValue();
    }

    private static void requireInfoTitle(JsonNode root) {
        JsonNode info = root.get("info");
        if (info == null || !info.isObject()) {
            throw new OpenApiParseException(pointer("info"), "缺少 info 对象（OpenAPI 3.x 必需）");
        }
        JsonNode title = info.get("title");
        if (title == null || !title.isTextual() || title.textValue().isBlank()) {
            throw new OpenApiParseException(pointer("info", "title"), "缺少 info.title 字段且必须是非空字符串（OpenAPI 3.x 必需）");
        }
    }

    /** JSON Pointer 转义：~ → ~0，/ → ~1。 */
    private static String escapeToken(String token) {
        return token.replace("~", "~0").replace("/", "~1");
    }

    private static String pointer(String... tokens) {
        StringBuilder sb = new StringBuilder();
        for (String token : tokens) {
            sb.append('/').append(escapeToken(token));
        }
        return sb.toString();
    }

    /**
     * operation 草稿：path+method 参与排序键比较（路径升序、方法字典序）。
     */
    private record OperationDraft(ObjectId id, ObjectId parentId, ObjectNode payload, String path, String method) {
    }
}
