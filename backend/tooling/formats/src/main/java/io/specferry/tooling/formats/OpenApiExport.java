package io.specferry.tooling.formats;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Objects;

/**
 * IR 对象清单导出为 OpenAPI 文档的结果。
 *
 * <p>{@code document} 的所有对象键按构造序写入（先排序后构建），同一输入两次 encode
 * 的序列化结果逐字节一致；用 {@code OpenApiCodec.toJsonString} 得到确定性的 JSON 文本。
 *
 * @param document OpenAPI 3.x 文档树
 * @param losses   导出降级项（如非 http 协议对象被跳过、manual.descriptionFile 无法内联）
 */
public record OpenApiExport(JsonNode document, List<ImportLoss> losses, List<Conflict> conflicts) {
    public record Candidate(String id, String name) {}
    public record Conflict(String method, String path, List<Candidate> candidates) {}

    public OpenApiExport {
        Objects.requireNonNull(document, "document must not be null");
        Objects.requireNonNull(losses, "losses must not be null");
        losses = List.copyOf(losses);
        conflicts = List.copyOf(conflicts);
    }
}
