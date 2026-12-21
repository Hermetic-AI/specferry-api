package io.specferry.adapters.file;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 安全 YAML 读写（docs/01 §2「规范化」：安全 YAML 1.2 解析；docs/01 §3：输出键序固定、两空格缩进）。
 *
 * <p>读取：SnakeYAML {@link SafeConstructor} + {@link LoaderOptions}——拒绝重复键、拒绝自定义标签、
 * 限制别名数量与文档大小（越界抛 YAMLException，包装为携带文件路径的 {@link IOException}）。
 * 写入：扁平 JSON 先按键名字典序重排（TreeMap 中转），再以块样式、两空格缩进、LF、UTF-8 输出；
 * 值只含 JSON 标量（字符串/整数/浮点/布尔/null），不会产生时间戳标签等 YAML 特有类型。
 * 未知扩展字段原样透传，不做白名单过滤。
 *
 * <p>本类无状态，实例可并发复用。
 */
final class SafeYaml {

    /** 别名数量上限（docs/01 §2「拒绝……无限别名」，防 YAML 别名炸弹）。 */
    private static final int MAX_ALIASES = 50;

    /** 单文档码点上限 3 MiB（docs/01 §2 防超大文档拖垮解析）。 */
    private static final int CODE_POINT_LIMIT = 3 * 1024 * 1024;

    /** 输出缩进空格数（docs/01 §3「两空格缩进」）。 */
    private static final int INDENT = 2;

    /** 块行宽禁用值：足够大，保证长行不折行，输出稳定。 */
    private static final int NO_LINE_WIDTH_LIMIT = -1;

    /** 输出选项全进程共享（不可变配置）；每次加载/写出新建 {@link Yaml} 实例（实例含解析状态）。 */
    private static final DumperOptions DUMPER_OPTIONS = new DumperOptions();

    static {
        DUMPER_OPTIONS.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        DUMPER_OPTIONS.setIndent(INDENT);
        // Windows 默认平台换行是 CRLF，这里强制 LF（docs/01 §3「*.yaml text eol=lf」）
        DUMPER_OPTIONS.setLineBreak(DumperOptions.LineBreak.UNIX);
        DUMPER_OPTIONS.setSplitLines(false);
        DUMPER_OPTIONS.setWidth(NO_LINE_WIDTH_LIMIT);
        DUMPER_OPTIONS.setAllowUnicode(true);
    }

    private SafeYaml() {
    }

    /**
     * 以安全约束解析一份 YAML 文档，根节点必须是映射。
     *
     * @param content YAML 文本
     * @param source  来源文件路径，仅用于异常信息定位
     * @return 根映射（键为字符串）
     * @throws IOException 文本非法（语法错误、重复键、自定义标签、别名越界、根不是映射）；
     *                     cause 保留原始 YAMLException
     */
    static Map<String, Object> loadRootMapping(String content, Path source) throws IOException {
        Object loaded;
        try {
            // 显式传入 LoaderOptions（SnakeYAML 的 Yaml(BaseConstructor) 会委托到已过时的重载），
            // 加载期设置以这里的 LoaderOptions 为准（别名上限、码点上限、禁重复键）
            LoaderOptions loadingConfig = loaderOptions();
            Yaml yaml = new Yaml(new SafeConstructor(loadingConfig),
                    new Representer(new DumperOptions()), new DumperOptions(), loadingConfig);
            loaded = yaml.load(content);
        } catch (RuntimeException e) {
            // YAMLException/ScannerException/ConstructorException 等都是 RuntimeException，cause 原样保留
            throw new IOException("YAML 解析失败: " + source, e);
        }
        if (loaded == null) {
            return new LinkedHashMap<>();
        }
        if (!(loaded instanceof Map)) {
            throw new IOException("YAML 根节点必须是映射: " + source);
        }
        Map<?, ?> raw = (Map<?, ?>) loaded;
        Map<String, Object> root = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            root.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return root;
    }

    /**
     * 把 JSON 对象序列化为规范 YAML：键名字典序（含嵌套）、两空格缩进、LF、UTF-8、块样式，
     * 无时间戳等标签（docs/01 §3「输出键序固定，两空格缩进」）。
     *
     * @param node JSON 对象（扁平形态）
     * @return YAML 文本（以换行结尾）
     */
    static String dumpSorted(ObjectNode node) {
        Yaml yaml = new Yaml(DUMPER_OPTIONS);
        return yaml.dump(toPlainTree(node));
    }

    /** 把 YAML 加载结果（Map/List/标量）转成等价 Jackson 树，供 {@code IrObjectMapper} 消费。 */
    static ObjectNode toObjectNode(Map<String, Object> root) throws IOException {
        JsonNode node = toJsonNode(root);
        if (!node.isObject()) {
            throw new IOException("YAML 根节点必须是映射");
        }
        return (ObjectNode) node;
    }

    /** LoaderOptions：禁重复键、限制别名数量与文档大小（docs/01 §2）。 */
    private static LoaderOptions loaderOptions() {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(MAX_ALIASES);
        options.setCodePointLimit(CODE_POINT_LIMIT);
        return options;
    }

    /** ObjectNode → 键名字典序的纯 Java 树（Map/List/标量），供 SnakeYAML dump。 */
    private static Map<String, Object> toPlainTree(ObjectNode node) {
        Map<String, Object> sorted = new TreeMap<>();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            sorted.put(entry.getKey(), toPlainValue(entry.getValue()));
        }
        return sorted;
    }

    private static Object toPlainValue(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isObject()) {
            return toPlainTree((ObjectNode) value);
        }
        if (value.isArray()) {
            // 数组保持原序（docs/01 §2：不能随意排序数组）
            ArrayNode array = (ArrayNode) value;
            List<Object> list = new ArrayList<>(array.size());
            array.forEach(item -> list.add(toPlainValue(item)));
            return list;
        }
        if (value.isTextual()) {
            return value.textValue();
        }
        if (value.isBoolean()) {
            return value.booleanValue();
        }
        if (value.isInt()) {
            return value.intValue();
        }
        if (value.isLong()) {
            return value.longValue();
        }
        if (value.isBigInteger()) {
            return value.bigIntegerValue();
        }
        if (value.isDouble() || value.isFloat()) {
            return value.doubleValue();
        }
        if (value.isBigDecimal()) {
            return value.decimalValue();
        }
        if (value.isBinary()) {
            // !!binary 等价物：JSON 无二进制，落盘为 Base64 字符串
            try {
                return java.util.Base64.getEncoder().encodeToString(value.binaryValue());
            } catch (IOException e) {
                throw new IllegalArgumentException("二进制字段转换失败", e);
            }
        }
        throw new IllegalArgumentException("不支持的 JSON 值类型: " + value.getNodeType());
    }

    /** YAML 加载结果 → Jackson 树；只接受 JSON 可表达的安全类型。 */
    private static JsonNode toJsonNode(Object value) throws IOException {
        if (value == null) {
            return JsonNodeFactory.instance.nullNode();
        }
        if (value instanceof Map<?, ?> map) {
            ObjectNode object = JsonNodeFactory.instance.objectNode();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                object.set(String.valueOf(entry.getKey()), toJsonNode(entry.getValue()));
            }
            return object;
        }
        if (value instanceof List<?> list) {
            ArrayNode array = JsonNodeFactory.instance.arrayNode(list.size());
            for (Object item : list) {
                array.add(toJsonNode(item));
            }
            return array;
        }
        if (value instanceof String text) {
            return JsonNodeFactory.instance.textNode(text);
        }
        if (value instanceof Boolean bool) {
            return JsonNodeFactory.instance.booleanNode(bool);
        }
        if (value instanceof Integer integer) {
            return JsonNodeFactory.instance.numberNode(integer);
        }
        if (value instanceof Long longValue) {
            return JsonNodeFactory.instance.numberNode(longValue);
        }
        if (value instanceof java.math.BigInteger bigInteger) {
            return JsonNodeFactory.instance.numberNode(bigInteger);
        }
        if (value instanceof Double doubleValue) {
            return JsonNodeFactory.instance.numberNode(doubleValue);
        }
        if (value instanceof Float floatValue) {
            return JsonNodeFactory.instance.numberNode(floatValue.doubleValue());
        }
        if (value instanceof BigDecimal decimal) {
            return JsonNodeFactory.instance.numberNode(decimal);
        }
        if (value instanceof byte[] bytes) {
            return JsonNodeFactory.instance.textNode(java.util.Base64.getEncoder().encodeToString(bytes));
        }
        throw new IOException("YAML 含 JSON 不可表达的值类型: " + value.getClass().getName());
    }
}
