package io.specferry.tooling.docs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.specferry.core.model.ObjectKind;
import io.specferry.core.model.revision.StoredObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 仅从本次发布的同一份版本对象解析引用，不读取执行值、示例或外部 URL。 */
final class SchemaFields {
    private static final String PREFIX = "#/components/schemas/";
    private final Map<String, StoredObject> models = new HashMap<>();

    SchemaFields(List<StoredObject> objects) {
        for (StoredObject object : objects) {
            if (object.kind() == ObjectKind.SCHEMA) {
                String name = object.payload().path("name").asText("");
                if (!name.isBlank()) {
                    // 不把同名不同 ID 的模型随意取其一。
                    models.put(name, models.containsKey(name) ? null : object);
                }
            }
        }
    }

    void append(StringBuilder body, String title, JsonNode part, JsonNode notes) {
        if (part == null || !part.isObject()) return;
        if (part.has("$ref")) body.append("<p>").append(escape(title)).append(" · 未解析引用</p>\n");
        JsonNode content = part.path("content");
        for (String mime : keys(content)) {
            JsonNode schema = content.path(mime).path("schema");
            if (!schema.isObject()) continue;
            String heading = title + " · " + mime;
            body.append("<h3>").append(escape(heading)).append("</h3>\n");
            if (part.path("description").isTextual()) {
                body.append("<p>").append(escape(part.path("description").textValue())).append("</p>\n");
            }
            body.append("<table><thead><tr><th>字段</th><th>类型 / 引用</th><th>必填</th><th>说明</th></tr></thead><tbody>\n");
            var table = new Table(body, heading, notes);
            table.walk(schema, List.of(), part.path("required").asBoolean(), 0);
            if (table.remaining < 0) body.append("<tr><td colspan=\"4\">结构过深或字段过多，已截断</td></tr>\n");
            body.append("</tbody></table>\n");
        }
    }

    private final class Table {
        final StringBuilder html;
        final String heading;
        final JsonNode notes;
        final Set<String> ancestry = new HashSet<>();
        int remaining = 1000;

        Table(StringBuilder html, String heading, JsonNode notes) {
            this.html = html;
            this.heading = heading;
            this.notes = notes;
        }

        void walk(JsonNode schema, List<String> path, boolean required, int depth) {
            if (depth > 12 || --remaining < 0) {
                remaining = -1;
                return;
            }
            String ref = schema.path("$ref").asText("");
            String pending = schema.path("x-specferry-pending-model").asText("");
            String name = ref.startsWith(PREFIX)
                    ? ref.substring(PREFIX.length()).replace("~1", "/").replace("~0", "~") : pending;
            StoredObject target = models.get(name);
            String type = schema.path("type").asText(schema.has("items") ? "array" : "object");
            if (!ref.isEmpty() || !pending.isEmpty()) {
                type = target != null && !ref.isEmpty() ? "引用 " + name : "未解析引用 " + name;
            }
            var key = JsonNodeFactory.instance.arrayNode().add(heading);
            path.forEach(key::add);
            String desc = notes.path(key.toString()).asText(schema.path("description").asText(""));
            html.append("<tr><td>").append(path.isEmpty() ? "$" : escape(String.join(".", path)))
                    .append("</td><td>").append(escape(type)).append("</td><td>").append(required ? "是" : "否")
                    .append("</td><td>").append(escape(desc)).append("</td></tr>\n");
            if (!ref.isEmpty() && target != null && ancestry.add(ref)) {
                walk(target.payload().path("schema"), path, required, depth + 1);
                ancestry.remove(ref);
            }
            if (schema.has("items")) {
                walk(schema.path("items"), path.isEmpty() ? List.of("[]") : path, false, depth + 1);
            }
            var must = new HashSet<String>();
            for (var field : schema.path("required")) must.add(field.asText());
            JsonNode properties = schema.path("properties");
            for (String field : keys(properties)) {
                if (remaining < 0) break;
                var child = new ArrayList<>(path);
                child.add(field);
                walk(properties.path(field), child, must.contains(field), depth + 1);
            }
            for (String variant : List.of("allOf", "oneOf", "anyOf")) {
                for (var alternative : schema.path(variant)) {
                    if (remaining < 0) break;
                    walk(alternative, path, required, depth + 1);
                }
            }
        }
    }

    private static List<String> keys(JsonNode object) {
        var names = new ArrayList<String>();
        object.fieldNames().forEachRemaining(names::add);
        names.sort(String::compareTo);
        return names;
    }

    private static String escape(String value) {
        return SafeMarkdown.escapeHtml(value);
    }
}
