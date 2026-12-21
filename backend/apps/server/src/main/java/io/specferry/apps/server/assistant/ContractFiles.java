package io.specferry.apps.server.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.apps.server.api.dto.SnapshotObject;
import io.specferry.apps.server.service.ChangeValidationException;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** 单次问答的只读文件视图。只保留可供检索的文档字段，不保留运行设置、示例值和环境。 */
final class ContractFiles {
    record Source(String id, String digest, String kind, String title, String method, String path, String folder) {}
    record File(Source source, ObjectNode body, String index, Set<String> refs) {}
    record Binding(String scenario, String fromId, String field, String toId, String target, boolean transformed) {}

    private static final Set<String> FIELDS = Set.of("type", "format", "title", "description", "name", "in",
            "schema", "required", "properties", "items", "additionalProperties", "oneOf", "allOf", "anyOf",
            "nullable", "minimum", "maximum", "minLength", "maxLength", "readOnly", "writeOnly", "deprecated",
            "parameters", "responses", "requestBody", "content", "headers", "fieldDescriptions", "$ref");
    private static final Set<String> MAPS = Set.of("properties", "responses", "content", "headers", "fieldDescriptions");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(?:bearer|basic)\\s+[\\w./+=~-]+|(?:authorization|cookie|password|secret|token|api[-_]?key|密码|密钥|令牌)[\"']?\\s*[:=]\\s*[^\\r\\n]+|\\bsk-[\\w-]{10,}|\\beyJ[\\w-]+\\.[\\w-]+\\.[\\w-]+");
    private static final String SCHEMA = "#/components/schemas/";
    private final Map<String, File> files = new LinkedHashMap<>();
    private final Map<String, Integer> schemaCounts = new HashMap<>();
    private final Map<String, List<Binding>> bindings = new HashMap<>();
    private final Map<String, String> folders = new HashMap<>();
    private final Map<String, String> parents = new HashMap<>();
    private int characters;

    static String clean(String text) {
        return SECRET.matcher(text).replaceAll("[已隐藏]");
    }

    static String question(String text) {
        return clean(text.replaceAll("(/[^\\s?]*)\\?[^\\s]+", "$1"));
    }

    private static String label(String text) {
        return clean(text.substring(0, Math.min(512, text.length())));
    }

    ContractFiles(List<SnapshotObject> snapshot) {
        for (var entry : snapshot) {
            var node = entry.object();
            if ("folder".equals(node.path("kind").asText())) {
                String id = node.path("id").asText();
                folders.put(id, label(node.path("name").asText()));
                parents.put(id, node.path("parentId").asText(""));
            }
        }
        for (var entry : snapshot) add(entry);
        for (var entry : snapshot) addBindings(entry.object());
    }

    // 只展示已保存的跨步骤字段绑定，不读取脚本、条件比较值、转换模板或运行记录。
    private void addBindings(ObjectNode scene) {
        if (!"scenario".equals(scene.path("kind").asText()) || scene.path("flowVersion").asInt() != 1) return;
        Map<String, String> earlier = new HashMap<>();
        String name = label(scene.path("name").asText());
        for (var step : scene.path("steps")) {
            String to = step.path("apiId").asText("");
            String stepId = step.path("id").asText("");
            if (!step.path("enabled").asBoolean(true) || stepId.isBlank() || !isOperation(to)) continue;
            for (var link : step.path("bindings")) {
                String from = earlier.get(link.path("source").asText(""));
                String type = link.path("target").asText("");
                String key = label(link.path("key").asText(""));
                String path = label(link.path("path").asText(""));
                if (from == null || !Set.of("path", "query", "body", "header").contains(type)
                        || key.isBlank() || path.isBlank()) continue;
                var binding = new Binding(name, from, path, to, type + "." + key,
                        link.hasNonNull("format") || link.hasNonNull("cast"));
                bindings.computeIfAbsent(to, k -> new ArrayList<>()).add(binding);
                if (!from.equals(to)) bindings.computeIfAbsent(from, k -> new ArrayList<>()).add(binding);
            }
            earlier.put(stepId, to);
        }
    }

    private boolean isOperation(String id) {
        return files.containsKey(id) && "operation".equals(files.get(id).source.kind);
    }

    List<Binding> bindings(String id) {
        return bindings.getOrDefault(id, List.of());
    }

    private void add(SnapshotObject entry) {
        var raw = entry.object();
        String kind = raw.path("kind").asText();
        String id = raw.path("id").asText("");
        if (id.isBlank()) return;
        var body = JsonNodeFactory.instance.objectNode();
        String title, method = "", path = "";
        var refs = new LinkedHashSet<String>();
        if ("schema".equals(kind)) {
            title = label(raw.path("name").asText());
            schemaCounts.merge(title, 1, Integer::sum);
            body.set("schema", project(raw.path("schema"), false, refs, 0));
        } else if ("operation".equals(kind) && "http".equalsIgnoreCase(raw.path("protocol").asText("http"))) {
            var contract = raw.path("contract");
            var manual = raw.path("manual");
            method = label(contract.path("method").asText()).toUpperCase(Locale.ROOT);
            path = label(contract.path("path").asText().split("[?#]", 2)[0]);
            if (path.isEmpty() || method.isEmpty()) return;
            title = label(manual.path("summary").asText(contract.path("summary").asText(path)));
            body.set("contract", project(contract, false, refs, 0));
            body.put("description", clean(manual.path("description").asText()));
            if (manual.has("fieldDescriptions")) {
                body.set("fieldDescriptions", project(manual.get("fieldDescriptions"), true, refs, 0));
            }
        } else return;
        String folder = folder(raw.path("parentId").asText(""), raw.path("folder").asText(""));
        var source = new Source(id, entry.digest(), kind, title, method, path, folder);
        String index = (title + " " + method + " " + path + " " + folder + " " + body).toLowerCase(Locale.ROOT);
        characters += index.length();
        if (characters > 12_000_000) throw new ChangeValidationException("lineId", "当前分支文档过大，暂不支持问答");
        files.put(id, new File(source, body, index, refs));
    }

    private String folder(String id, String fallback) {
        var parts = new ArrayDeque<String>();
        while (folders.containsKey(id) && parts.size() < 24) {
            parts.addFirst(folders.get(id));
            id = parents.get(id);
        }
        return parts.isEmpty() ? label(fallback) : String.join("/", parts);
    }

    private JsonNode project(JsonNode value, boolean map, Set<String> refs, int depth) {
        var json = JsonNodeFactory.instance;
        if (depth > 48) return json.textNode("[深度超限]");
        if (value.isArray()) {
            var array = json.arrayNode();
            value.forEach(child -> array.add(project(child, false, refs, depth + 1)));
            return array;
        }
        if (value.isObject()) {
            var result = json.objectNode();
            value.properties().forEach(entry -> {
                String key = entry.getKey();
                if (!map && !FIELDS.contains(key)) return;
                if (!map && "$ref".equals(key)) {
                    String ref = entry.getValue().asText();
                    if (!ref.startsWith(SCHEMA)) {
                        result.put(key, "[外部引用未解析]");
                        return;
                    }
                    refs.add(clean(ref.substring(SCHEMA.length()).split("/", 2)[0]));
                }
                result.set(label(key), project(entry.getValue(), !map && MAPS.contains(key), refs, depth + 1));
            });
            return result;
        }
        return value.isTextual() ? json.textNode(clean(value.textValue())) : value;
    }

    File get(String id) { return files.get(id); }

    boolean ambiguous(File file) {
        return ("schema".equals(file.source.kind) && schemaCounts.get(file.source.title) > 1) ||
                file.refs.stream().anyMatch(name -> schemaCounts.getOrDefault(name, 0) > 1);
    }

    private boolean refersTo(File from, Source to) {
        return "schema".equals(to.kind) && schemaCounts.get(to.title) == 1 && from.refs.contains(to.title);
    }

    List<Source> references(File file) {
        return files.values().stream().filter(other ->
                refersTo(file, other.source) || refersTo(other, file.source))
                .map(File::source).toList();
    }

    List<Source> search(String query) {
        return search(query, null);
    }

    private Stream<File> scoped(String objectId) {
        return objectId == null ? files.values().stream() : Stream.ofNullable(get(objectId));
    }

    List<Source> search(String query, String objectId) {
        var terms = Arrays.stream(query.toLowerCase(Locale.ROOT).strip().split("\\s+"))
                .filter(t -> !t.isBlank()).limit(8).toList();
        return scoped(objectId).filter(f -> terms.stream().allMatch(t ->
                        f.index.contains(t) || matchesPath(f.source.path, t)))
                .map(File::source).sorted(Comparator.comparingInt(s ->
                        s.path.equalsIgnoreCase(query) || s.title.equalsIgnoreCase(query) ? 0 :
                        terms.stream().anyMatch(t -> (s.title + " " + s.path).toLowerCase(Locale.ROOT).contains(t)) ? 1 : 2))
                .toList();
    }

    // 示例只从已脱敏的索引标题和路径生成，优先提供接口路径和模型名。
    List<String> examples(String objectId) {
        var examples = new LinkedHashSet<String>();
        scoped(objectId).map(File::source).filter(s -> !s.path.isEmpty()).findFirst().ifPresent(s -> {
            addExample(examples, s.title);
            addExample(examples, s.method + " " + s.path);
        });
        scoped(objectId).map(File::source).filter(s -> "schema".equals(s.kind))
                .findFirst().ifPresent(s -> addExample(examples, s.title));
        scoped(objectId).map(File::source).limit(8).forEach(s -> addExample(examples, s.title));
        return examples.stream().limit(4).toList();
    }

    private static void addExample(Set<String> examples, String text) {
        text = text.strip();
        if (!text.isEmpty() && text.length() <= 96 && !text.contains("[已隐藏]") && question(text).equals(text)) {
            examples.add(text);
        }
    }

    List<String> suggestions(String query, String objectId) {
        // 只简化输入并验证短词命中，不把问句当成语义检索或自动重试。
        String[] parts = query.split("[\\s,，。?!？！、]+|请问|哪些|哪个|接口|用到了?|查询|详情|怎么|如何|调用|返回|字段|参数|模型|有没有|在哪|的|用");
        var suggested = Arrays.stream(parts).filter(s -> s.length() >= 2 && s.length() <= 64)
                .filter(s -> !s.equals(query) && !s.contains("[已隐藏]")).distinct().limit(6)
                .filter(s -> {
                    String term = s.toLowerCase(Locale.ROOT);
                    return scoped(objectId).anyMatch(f -> f.index.contains(term) || matchesPath(f.source.path, term));
                }).limit(3).toList();
        return suggested.isEmpty() ? examples(objectId) : suggested;
    }

    private static boolean matchesPath(String template, String query) {
        if (!query.startsWith("/") || !template.startsWith("/")) return false;
        String[] actual = query.split("/");
        String[] expected = template.split("/");
        if (actual.length != expected.length) return false;
        for (int i = 1; i < actual.length; i++) {
            String segment = expected[i];
            if (!actual[i].isBlank() && (segment.startsWith(":")
                    || segment.startsWith("{") && segment.endsWith("}"))) continue;
            if (!segment.equalsIgnoreCase(actual[i])) return false;
        }
        return true;
    }
}
