package io.specferry.tooling.formats;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.specferry.core.model.IrObject;
import org.yaml.snakeyaml.LoaderOptions;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

/**
 * OpenAPI 3.x 双向转换门面（docs/03 §3 FormatCodec 的 P0 落地）。
 *
 * <p>入口三件事：
 * <ul>
 *   <li>{@link #probe(byte[])}：探测输入是否为本格式及置信度，永不抛出；</li>
 *   <li>{@link #decode(byte[])}：OpenAPI（JSON/YAML 自动识别）→ IR 对象集合 + 损失报告；</li>
 *   <li>{@link #encode(List)}：IR 对象集合 → OpenAPI 文档树 + 导出降级项。</li>
 * </ul>
 *
 * <p>确定性：encode 对所有集合先排序再构建，对象键按构造序写入，
 * 同一输入两次 encode 的 {@link #toJsonString} 输出逐字节一致。
 */
public final class OpenApiCodec {

    /** 格式标识，写入能力清单与损失报告 {@code target} 字段。 */
    public static final String FORMAT_ID = "openapi";

    /** P0 支持的版本区间描述。 */
    public static final String SUPPORTED_VERSION_RANGE = "3.x";

    /** 探测置信度：识别到 openapi 字段。 */
    public static final String CONFIDENCE_HIGH = "high";

    /** 探测置信度：不是本格式或无法解析。 */
    public static final String CONFIDENCE_NONE = "none";

    private static final String FORMAT_ID_UNKNOWN = "unknown";

    /** 单文件输入上限（docs/03 §3 建议的 50 MiB）。 */
    private static final long MAX_INPUT_BYTES = 50L * 1024 * 1024;

    /** YAML 加载上限，与 {@link #MAX_INPUT_BYTES} 对齐并留余量。 */
    private static final int YAML_CODE_POINT_LIMIT = 64 * 1024 * 1024;

    /** 嵌套深度上限（B12）：防止超深 JSON/YAML 触发栈溢出或解析资源耗尽。 */
    public static final int MAX_NESTING_DEPTH = 64;

    /** 树构建与序列化共用；键序由构建方控制。 */
    static final ObjectMapper JSON_MAPPER = buildJsonMapper();

    /**
     * 安全 YAML：拒绝重复键（docs/01 规范化要求）、放宽到 64 MiB；SnakeYAML 2.x 默认
     * 不再实例化任意类，危险全局标签会解析失败并被包装为 {@link OpenApiParseException}。
     */
    static final ObjectMapper YAML_MAPPER = buildYamlMapper();

    private static ObjectMapper buildJsonMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.getFactory().setStreamReadConstraints(
                StreamReadConstraints.builder().maxNestingDepth(MAX_NESTING_DEPTH).build());
        return mapper;
    }

    private static ObjectMapper buildYamlMapper() {
        LoaderOptions loaderOptions = new LoaderOptions();
        loaderOptions.setAllowDuplicateKeys(false);
        loaderOptions.setCodePointLimit(YAML_CODE_POINT_LIMIT);
        loaderOptions.setNestingDepthLimit(MAX_NESTING_DEPTH);
        // 2.21 起 YAMLMapper.builder() 不再继承工厂级 Builder，经 YAMLFactory.builder() 注入 LoaderOptions
        YAMLFactory factory = YAMLFactory.builder().loaderOptions(loaderOptions).build();
        factory.setStreamReadConstraints(
                StreamReadConstraints.builder().maxNestingDepth(MAX_NESTING_DEPTH).build());
        return new YAMLMapper(factory);
    }

    private OpenApiCodec() {
    }

    /**
     * 探测输入格式与置信度，永不抛出。
     *
     * <p>能按 JSON 或 YAML 解析出对象根且含文本型 {@code openapi} 字段即 high；
     * 否则 none。不校验版本区间，具体版本限制由 decode 给出。
     */
    public static ProbeResult probe(byte[] bytes) {
        try {
            JsonNode root = parseDocument(bytes);
            if (root.isObject()) {
                JsonNode version = root.get("openapi");
                if (version != null && version.isTextual() && !version.textValue().isBlank()) {
                    return new ProbeResult(FORMAT_ID, CONFIDENCE_HIGH, "openapi " + version.textValue());
                }
                return new ProbeResult(FORMAT_ID_UNKNOWN, CONFIDENCE_NONE, "结构是对象文档，但缺少 openapi 字段");
            }
            return new ProbeResult(FORMAT_ID_UNKNOWN, CONFIDENCE_NONE, "文档根不是 JSON 对象");
        } catch (OpenApiParseException e) {
            return new ProbeResult(FORMAT_ID_UNKNOWN, CONFIDENCE_NONE, e.getMessage());
        }
    }

    /** 导入：OpenAPI 文档（JSON 或 YAML）→ IR 对象集合 + 损失报告。 */
    public static OpenApiImport decode(byte[] bytes) {
        return OpenApiImporter.decode(bytes);
    }

    /** 导出：IR 对象集合 → OpenAPI 文档树 + 导出降级项。 */
    public static OpenApiExport encode(List<IrObject> objects) {
        return OpenApiExporter.encode(objects);
    }

    /**
     * 序列化为确定性的 JSON 文本（两空格缩进）。同一文档树两次输出逐字节一致。
     */
    public static String toJsonString(JsonNode document) {
        Objects.requireNonNull(document, "document must not be null");
        try {
            return JSON_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(document);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("OpenAPI 文档序列化失败", e);
        }
    }

    /**
     * JSON 优先解析，失败回落 YAML，两形态都失败抛 {@link OpenApiParseException}。
     * YAML 拒绝重复键并限制输入体量。
     */
    static JsonNode parseDocument(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new OpenApiParseException("输入为空");
        }
        if (bytes.length > MAX_INPUT_BYTES) {
            throw new OpenApiParseException("输入超过单文件 " + MAX_INPUT_BYTES / (1024 * 1024) + " MiB 上限");
        }
        try {
            return JSON_MAPPER.readTree(bytes);
        } catch (IOException | RuntimeException jsonEx) {
            try {
                return YAML_MAPPER.readTree(bytes);
            } catch (IOException | RuntimeException yamlEx) {
                throw new OpenApiParseException("无法按 JSON 或 YAML 解析: " + rootMessage(yamlEx));
            }
        }
    }

    private static String rootMessage(Throwable e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    /**
     * 探测结果。
     *
     * @param formatId   识别出的格式标识（openapi / unknown）
     * @param confidence 置信度（high / none）
     * @param detail     说明文本
     */
    public record ProbeResult(String formatId, String confidence, String detail) {

        public ProbeResult {
            Objects.requireNonNull(formatId, "formatId must not be null");
            Objects.requireNonNull(confidence, "confidence must not be null");
            Objects.requireNonNull(detail, "detail must not be null");
        }

        /** 是否达到可解码的置信度。 */
        public boolean isDecodable() {
            return CONFIDENCE_HIGH.equals(confidence) && FORMAT_ID.equals(formatId);
        }
    }
}
