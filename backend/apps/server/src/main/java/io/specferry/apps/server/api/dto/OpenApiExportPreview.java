package io.specferry.apps.server.api.dto;

import io.specferry.tooling.formats.OpenApiExport;

import java.util.List;

/** 预览绑定服务端实际读取的协作线版本。仅传出可选择的对象标识与名称。 */
public record OpenApiExportPreview(long rev, List<Conflict> conflicts, List<LossView> losses) {
    public record Selection(Long expectedRev, List<String> keep) {}
    public record Candidate(String id, String name) {}
    public record Conflict(String method, String path, List<Candidate> candidates) {}

    public static OpenApiExportPreview of(long rev, OpenApiExport result) {
        return new OpenApiExportPreview(rev, result.conflicts().stream()
                .map(c -> new Conflict(c.method(), c.path(), c.candidates().stream()
                        .map(o -> new Candidate(o.id(), o.name())).toList())).toList(),
                result.losses().stream().map(LossView::of).toList());
    }
}
