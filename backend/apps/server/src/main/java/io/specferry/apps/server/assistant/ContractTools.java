package io.specferry.apps.server.assistant;

import com.fasterxml.jackson.databind.json.JsonMapper;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.specferry.apps.server.assistant.ContractFiles.Source;
import java.util.*;

/** 每轮创建，工具参数无法指定用户、项目或分支。 */
public final class ContractTools {
    private static final JsonMapper JSON = new JsonMapper();
    private final ContractFiles files;
    private final Runnable verify;
    private final Map<String, Source> opened = new LinkedHashMap<>();
    private final List<String> actions = new ArrayList<>();
    private List<Source> candidates = List.of();
    private int remaining = 16;

    ContractTools(ContractFiles files, Runnable verify) {
        this.files = files;
        this.verify = verify;
    }

    private boolean allowed() {
        if (--remaining < 0) return false;
        verify.run();
        return true;
    }

    @Tool(name = "search", readOnly = true, description = "按接口名、方法、路径、目录、模型或字段搜索。多个词须同时命中，空串浏览目录。")
    public synchronized String search(@ToolParam(name = "query") String query,
            @ToolParam(name = "offset", required = false) Integer offset) {
        if (!allowed()) return "工具预算已用完";
        if (query == null || query.length() > 180) return "请给出简短关键词";
        var matches = files.search(query);
        if (!matches.isEmpty()) candidates = matches;
        actions.add("检索目录，匹配 " + matches.size() + " 项");
        return page(matches, offset);
    }

    private String page(List<?> sources, Integer offset) {
        return page(sources, offset, null);
    }

    private String page(List<?> sources, Integer offset, String warning) {
        int from = offset == null ? 0 : Math.min(sources.size(), Math.max(0, offset));
        int end = Math.min(from + 12, sources.size());
        var result = JSON.createObjectNode().put("total", sources.size())
                .put("nextOffset", end == sources.size() ? -1 : end);
        result.set("matches", JSON.valueToTree(sources.subList(from, end)));
        if (warning != null) result.put("warning", warning);
        return result.toString();
    }

    @Tool(name = "read", readOnly = true, description = "按搜索结果 id 读取接口或模型。内容较长时用 nextOffset 继续读取。")
    public synchronized String read(@ToolParam(name = "id") String id,
            @ToolParam(name = "offset", required = false) Integer offset) {
        if (!allowed()) return "工具预算已用完";
        var file = files.get(id);
        if (file == null) return "未找到可读文件";
        var source = file.source();
        opened.put(id, source);
        actions.add("阅读 " + source.title());
        String text = file.body().toString();
        int from = Math.min(text.length(), offset == null ? 0 : Math.max(0, offset));
        int end = Math.min(from + 6500, text.length());
        return JSON.valueToTree(Map.of("source", source, "content", text.substring(from, end),
                "nextOffset", end == text.length() ? -1 : end)).toString();
    }

    @Tool(name = "references", readOnly = true, description = "查接口引用的模型，或查模型的直接引用与被引用项。请 read 核实引用方向和位置。")
    public synchronized String references(@ToolParam(name = "id") String id,
            @ToolParam(name = "offset", required = false) Integer offset) {
        if (!allowed()) return "工具预算已用完";
        var file = files.get(id);
        if (file == null) return "未找到可读文件";
        actions.add("检查引用 " + file.source().title());
        String warning = files.ambiguous(file) ? "存在同名模型，已跳过无法唯一确定的引用" : null;
        if (warning != null) actions.add(warning);
        return page(files.references(file), offset, warning);
    }

    synchronized List<Source> sources() { return List.copyOf(opened.values()); }
    synchronized List<Source> candidates() { return candidates; }
    synchronized List<String> actions() { return List.copyOf(actions); }

    @Tool(name = "trace_flow", readOnly = true, description = "按接口 id 查团队场景实际配置的字段绑定。fromId 是上游接口，toId 是下游接口，请 read 两端核对。")
    public synchronized String traceFlow(@ToolParam(name = "id") String id,
            @ToolParam(name = "offset", required = false) Integer offset) {
        if (!allowed()) return "工具预算已用完";
        if (files.get(id) == null) return "未找到可读文件";
        var edges = files.bindings(id);
        actions.add("核对团队场景，匹配 " + edges.size() + " 条绑定");
        int start = offset == null ? 0 : Math.max(0, offset);
        edges.stream().skip(start).limit(12).forEach(edge -> actions.add(
                edge.scenario() + " · " + files.get(edge.fromId()).source().title() + " " + edge.field()
                + (edge.transformed() ? " → 转换 → " : " → ")
                + files.get(edge.toId()).source().title() + " " + edge.target()));
        return page(edges, offset);
    }
}
