package io.specferry.tooling.formats;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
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
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * IR → OpenAPI 的编码（docs/03 §3 snapshot → select → preflight → encode 的 P0 落地）。
 *
 * <p>确定性：先排序后构建——path 升序、pathItem 内方法按 get/put/post/delete/options/head/
 * patch/trace 固定序、schemas 与 tags 按名字典序、对象键按固定顺序写入，同一输入两次
 * encode 的序列化结果逐字节一致。
 *
 * <p>重建规则：operation 按 contract.path 分组合并进同一 pathItem；info.title/version、
 * servers/security/securitySchemes/全局 tags 从 settings payload 还原（无全局 tags 时由
 * folder 集合推导）；components.schemas 从 schema 对象重建；settings payload 的
 * extensions 子节点回写到文档顶层。openapi 版本优先取 settings 的 openapiVersion，
 * 否则写 3.0.3。
 *
 * <p>preflight（IllegalArgumentException）：至多一个 settings；operation 必须携带
 * contract.method（8 个 HTTP 方法之一）与以 / 开头的 contract.path；folder 必须有 name 且
 * 不重名；schema 必须有 name 与 schema 子树。导出降级项（warning，不阻断）：非 operation/
 * schema/settings/folder 种类跳过、非 http 协议 operation 跳过、manual.descriptionFile
 * 无法内联、parentId 指向不存在的 folder、相同 path+method 变体冲突（blocked：保留
 * orderKey 最小者，其余上报阻断条目，由调用方决定是否终止）。
 */
public final class OpenApiExporter {

    /** pathItem 内方法的固定输出顺序（OpenAPI 惯例序，保证确定性）。 */
    private static final List<String> METHOD_OUTPUT_ORDER =
            List.of("get", "put", "post", "delete", "options", "head", "patch", "trace");

    private static final Set<String> EXPORTABLE_METHODS = Set.of("get", "put", "post", "delete", "options", "head", "patch", "trace");

    /** 已被重建处理的顶层键；extensions 子节点中与之重名的键无法回写顶层，记损失。 */
    private static final Set<String> KNOWN_TOP_LEVEL_KEYS =
            Set.of("openapi", "info", "paths", "components", "servers", "security", "tags", "webhooks");

    private static final String PROTOCOL_HTTP = "http";
    private static final String FALLBACK_OPENAPI_VERSION = "3.0.3";
    private static final String DEFAULT_TITLE = "API";
    private static final String DEFAULT_VERSION = "1.0.0";
    private static final String ROOT_POINTER = "";

    // 损失原因码（导出侧）
    private static final String REASON_KIND_NOT_EXPORTABLE = "KIND_NOT_EXPORTABLE";
    private static final String REASON_PROTOCOL_NOT_EXPORTABLE = "PROTOCOL_NOT_EXPORTABLE";
    private static final String REASON_DESCRIPTION_FILE_NOT_INLINED = "DESCRIPTION_FILE_NOT_INLINED";
    private static final String REASON_DUPLICATE_PATH_METHOD = "DUPLICATE_PATH_METHOD";
    private static final String REASON_PARENT_FOLDER_UNRESOLVED = "PARENT_FOLDER_UNRESOLVED";
    private static final String REASON_EXTENSION_COLLISION = "EXTENSION_COLLIDES_WITH_STANDARD_FIELD";
    private static final String REASON_TITLE_DEFAULTED = "SETTINGS_TITLE_MISSING";
    private static final String REASON_VERSION_DEFAULTED = "SETTINGS_VERSION_MISSING";

    private OpenApiExporter() {
    }

    /** 编码入口，见类说明。 */
    public static OpenApiExport encode(List<IrObject> objects) {
        Objects.requireNonNull(objects, "objects must not be null");
        List<ImportLoss> losses = new ArrayList<>();

        IrObject settings = null;
        TreeMap<String, IrObject> folders = new TreeMap<>();
        Map<ObjectId, String> folderNames = new LinkedHashMap<>();
        List<OperationSlot> operations = new ArrayList<>();
        TreeMap<String, IrObject> schemas = new TreeMap<>();

        for (IrObject object : objects) {
            Objects.requireNonNull(object, "objects 含 null 元素");
            switch (object.kind()) {
                case SETTINGS -> {
                    if (settings != null) {
                        throw new IllegalArgumentException(
                                "至多一个 settings 对象，发现第二个: " + object.id().value());
                    }
                    settings = object;
                }
                case FOLDER -> collectFolder(object, folders, folderNames);
                case OPERATION -> collectOperation(object, operations, losses);
                case SCHEMA -> collectSchema(object, schemas);
                default -> losses.add(ImportLoss.warning(object.id().value(), ROOT_POINTER, REASON_KIND_NOT_EXPORTABLE,
                        "kind=" + object.kind().code() + " 无法写入 OpenAPI 文档，已跳过"));
            }
        }

        ObjectNode document = buildDocument(settings, folders, folderNames, operations, schemas, losses);
        return new OpenApiExport(document, losses);
    }

    // ------------------------------------------------------------------
    // preflight 分拣
    // ------------------------------------------------------------------

    private static void collectFolder(IrObject object, TreeMap<String, IrObject> folders, Map<ObjectId, String> folderNames) {
        String name = requirePayloadText(object, "name");
        if (folders.containsKey(name)) {
            throw new IllegalArgumentException("目录重名无法生成唯一 tag: " + name + "（id=" + object.id().value() + "）");
        }
        folders.put(name, object);
        folderNames.put(object.id(), name);
    }

    private static void collectOperation(IrObject object, List<OperationSlot> operations, List<ImportLoss> losses) {
        JsonNode contract = object.payload().get("contract");
        if (contract == null || !contract.isObject()) {
            throw new IllegalArgumentException("operation " + object.id().value() + " 缺少 contract 对象");
        }
        JsonNode method = contract.get("method");
        if (method == null || !method.isTextual() || method.textValue().isBlank()) {
            throw new IllegalArgumentException("operation " + object.id().value() + " 缺少 contract.method 字段");
        }
        String methodKey = method.textValue().trim().toLowerCase(Locale.ROOT);
        if (!EXPORTABLE_METHODS.contains(methodKey)) {
            throw new IllegalArgumentException(
                    "operation " + object.id().value() + " 的 contract.method 不是可写出的 HTTP 方法: " + method.textValue());
        }
        JsonNode path = contract.get("path");
        if (path == null || !path.isTextual() || !path.textValue().startsWith("/")) {
            throw new IllegalArgumentException(
                    "operation " + object.id().value() + " 的 contract.path 必须是以 / 开头的字符串");
        }
        JsonNode protocol = object.payload().get("protocol");
        if (protocol == null || !protocol.isTextual() || !PROTOCOL_HTTP.equals(protocol.textValue())) {
            losses.add(ImportLoss.warning(object.id().value(), ROOT_POINTER, REASON_PROTOCOL_NOT_EXPORTABLE,
                    "protocol=" + (protocol == null || protocol.isNull() ? "缺省" : protocol.asText())
                            + " 无法写入 OpenAPI，该 operation 已跳过"));
            return;
        }
        operations.add(new OperationSlot(object, path.textValue(), methodKey));
    }

    private static void collectSchema(IrObject object, TreeMap<String, IrObject> schemas) {
        String name = requirePayloadText(object, "name");
        JsonNode schema = object.payload().get("schema");
        if (schema == null || !schema.isObject()) {
            throw new IllegalArgumentException("schema " + object.id().value() + " 缺少 schema 子对象");
        }
        if (schemas.containsKey(name)) {
            throw new IllegalArgumentException("schema 重名无法写入 components.schemas: " + name + "（id=" + object.id().value() + "）");
        }
        schemas.put(name, object);
    }

    private static String requirePayloadText(IrObject object, String field) {
        JsonNode value = object.payload().get(field);
        if (value == null || !value.isTextual() || value.textValue().isBlank()) {
            throw new IllegalArgumentException(object.kind().code() + " " + object.id().value() + " 缺少 " + field + " 字段");
        }
        return value.textValue();
    }

    // ------------------------------------------------------------------
    // 文档重建（先排序后构建）
    // ------------------------------------------------------------------

    private static ObjectNode buildDocument(IrObject settings, TreeMap<String, IrObject> folders,
                                            Map<ObjectId, String> folderNames, List<OperationSlot> operations,
                                            TreeMap<String, IrObject> schemas, List<ImportLoss> losses) {
        ObjectNode document = OpenApiCodec.JSON_MAPPER.createObjectNode();
        document.put("openapi", resolveOpenapiVersion(settings));
        writeInfo(document.putObject("info"), settings, losses);
        copyFromSettings(settings, "servers", document);
        copyFromSettings(settings, "security", document);
        writeTags(document, settings, folders);
        writePaths(document.putObject("paths"), operations, folderNames, losses);
        writeComponents(document, settings, schemas);
        writeExtensions(document, settings, losses);
        return document;
    }

    private static String resolveOpenapiVersion(IrObject settings) {
        if (settings == null) {
            return FALLBACK_OPENAPI_VERSION;
        }
        JsonNode version = settings.payload().get("openapiVersion");
        if (version != null && version.isTextual() && version.textValue().startsWith("3")) {
            return version.textValue();
        }
        return FALLBACK_OPENAPI_VERSION;
    }

    private static void writeInfo(ObjectNode info, IrObject settings, List<ImportLoss> losses) {
        String title = DEFAULT_TITLE;
        String version = DEFAULT_VERSION;
        if (settings != null) {
            JsonNode titleNode = settings.payload().get("title");
            JsonNode versionNode = settings.payload().get("version");
            if (titleNode != null && titleNode.isTextual() && !titleNode.textValue().isBlank()) {
                title = titleNode.textValue();
            } else {
                losses.add(ImportLoss.warning(settings.id().value(), pointer("title"), REASON_TITLE_DEFAULTED,
                        "settings 缺少 title，导出按 \"" + DEFAULT_TITLE + "\" 补齐"));
            }
            if (versionNode != null && versionNode.isTextual() && !versionNode.textValue().isBlank()) {
                version = versionNode.textValue();
            } else {
                losses.add(ImportLoss.warning(settings.id().value(), pointer("version"), REASON_VERSION_DEFAULTED,
                        "settings 缺少 version，导出按 " + DEFAULT_VERSION + " 补齐"));
            }
        }
        info.put("title", title);
        info.put("version", version);
    }

    private static void copyFromSettings(IrObject settings, String field, ObjectNode document) {
        if (settings == null) {
            return;
        }
        JsonNode value = settings.payload().get(field);
        if (value != null && !value.isNull()) {
            document.set(field, value.deepCopy());
        }
    }

    /** 全局 tags 原样还原；缺省时由 folder 集合按名字典序推导。 */
    private static void writeTags(ObjectNode document, IrObject settings, TreeMap<String, IrObject> folders) {
        JsonNode globalTags = settings == null ? null : settings.payload().get("tags");
        if (globalTags != null && globalTags.isArray()) {
            document.set("tags", globalTags.deepCopy());
            return;
        }
        if (!folders.isEmpty()) {
            ArrayNode tags = document.putArray("tags");
            for (String name : folders.keySet()) {
                tags.addObject().put("name", name);
            }
        }
    }

    private static void writePaths(ObjectNode paths, List<OperationSlot> operations,
                                   Map<ObjectId, String> folderNames, List<ImportLoss> losses) {
        Map<String, Map<String, List<OperationSlot>>> byPath = new TreeMap<>();
        for (OperationSlot slot : operations) {
            byPath.computeIfAbsent(slot.path(), key -> new TreeMap<>())
                    .computeIfAbsent(slot.method(), key -> new ArrayList<>())
                    .add(slot);
        }
        for (Map.Entry<String, Map<String, List<OperationSlot>>> pathEntry : byPath.entrySet()) {
            ObjectNode pathItem = paths.putObject(pathEntry.getKey());
            for (String method : METHOD_OUTPUT_ORDER) {
                List<OperationSlot> variants = pathEntry.getValue().get(method);
                if (variants == null) {
                    continue;
                }
                variants.sort(Comparator.comparing((OperationSlot slot) -> slot.object().orderKey())
                        .thenComparing(slot -> slot.object().id().value()));
                OperationSlot winner = variants.get(0);
                for (int i = 1; i < variants.size(); i++) {
                    OperationSlot dropped = variants.get(i);
                    losses.add(ImportLoss.blocked(dropped.object().id().value(), ROOT_POINTER, REASON_DUPLICATE_PATH_METHOD,
                            "相同 path+method 变体须选取或拆分：保留 orderKey=" + winner.object().orderKey()
                                    + " 的对象，丢弃 " + dropped.object().orderKey()));
                }
                pathItem.set(method, toOperationNode(winner, folderNames, losses));
            }
        }
    }

    private static ObjectNode toOperationNode(OperationSlot slot, Map<ObjectId, String> folderNames, List<ImportLoss> losses) {
        IrObject object = slot.object();
        ObjectNode payload = object.payload();
        ObjectNode node = OpenApiCodec.JSON_MAPPER.createObjectNode();

        if (object.parentId() != null) {
            String folderName = folderNames.get(object.parentId());
            if (folderName != null) {
                node.putArray("tags").add(folderName);
            } else {
                losses.add(ImportLoss.warning(object.id().value(), ROOT_POINTER, REASON_PARENT_FOLDER_UNRESOLVED,
                        "parentId 指向的 folder 不在输入清单，导出忽略 tags"));
            }
        }

        JsonNode manual = payload.get("manual");
        if (manual != null && manual.isObject()) {
            JsonNode summary = manual.get("summary");
            if (summary != null && summary.isTextual()) {
                node.put("summary", summary.textValue());
            }
            JsonNode descriptionFile = manual.get("descriptionFile");
            if (descriptionFile != null && descriptionFile.isTextual()) {
                losses.add(ImportLoss.warning(object.id().value(), pointer("manual", "descriptionFile"),
                        REASON_DESCRIPTION_FILE_NOT_INLINED,
                        "描述文件不写入 OpenAPI；请将正文合并进 manual.description 或另存 sidecar"));
            }
            JsonNode description = manual.get("description");
            if (description != null && description.isTextual()) {
                node.put("description", description.textValue());
            }
        }

        JsonNode contract = payload.get("contract");
        JsonNode parameters = contract.get("parameters");
        if (parameters != null && parameters.isArray()) {
            node.set("parameters", parameters.deepCopy());
        }
        JsonNode requestBody = contract.get("requestBody");
        if (requestBody != null && requestBody.isObject()) {
            node.set("requestBody", requestBody.deepCopy());
        }
        JsonNode responses = contract.get("responses");
        if (responses != null && responses.isObject()) {
            node.set("responses", responses.deepCopy());
        }
        return node;
    }

    private static void writeComponents(ObjectNode document, IrObject settings, TreeMap<String, IrObject> schemas) {
        JsonNode securitySchemes = settings == null ? null : settings.payload().get("securitySchemes");
        if (schemas.isEmpty() && (securitySchemes == null || securitySchemes.isNull())) {
            return;
        }
        ObjectNode components = document.putObject("components");
        if (!schemas.isEmpty()) {
            ObjectNode schemasNode = components.putObject("schemas");
            for (String name : schemas.keySet()) {
                schemasNode.set(name, schemas.get(name).payload().get("schema").deepCopy());
            }
        }
        if (securitySchemes != null && !securitySchemes.isNull()) {
            components.set("securitySchemes", securitySchemes.deepCopy());
        }
    }

    /** settings payload 的 extensions 子节点按字典序回写文档顶层。 */
    private static void writeExtensions(ObjectNode document, IrObject settings, List<ImportLoss> losses) {
        if (settings == null) {
            return;
        }
        JsonNode extensions = settings.payload().get("extensions");
        if (extensions == null || !extensions.isObject()) {
            return;
        }
        List<String> keys = new ArrayList<>();
        for (Map.Entry<String, JsonNode> entry : ((ObjectNode) extensions).properties()) {
            keys.add(entry.getKey());
        }
        for (String key : keys) {
            if (KNOWN_TOP_LEVEL_KEYS.contains(key)) {
                losses.add(ImportLoss.warning(settings.id().value(), pointer("extensions", key),
                        REASON_EXTENSION_COLLISION, "扩展键与 OpenAPI 标准顶层字段重名，无法回写顶层，已跳过"));
                continue;
            }
            document.set(key, extensions.get(key).deepCopy());
        }
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private static String pointer(String... tokens) {
        StringBuilder sb = new StringBuilder();
        for (String token : tokens) {
            sb.append('/').append(token.replace("~", "~0").replace("/", "~1"));
        }
        return sb.toString();
    }

    /**
     * operation 输出槽：path+method 用于分组，重复变体按 orderKey 仲裁。
     */
    private record OperationSlot(IrObject object, String path, String method) {
    }
}
