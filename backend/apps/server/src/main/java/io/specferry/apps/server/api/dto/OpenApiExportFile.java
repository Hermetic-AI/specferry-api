package io.specferry.apps.server.api.dto;

/**
 * OpenAPI 导出的下载载荷：不是 JSON 响应体 DTO，而是由 Controller 直接写出的
 * 文档文本与其元数据。
 *
 * @param body             文档文本；json 为确定性 JSON（同一对象清单两次导出逐字节一致），
 *                         yaml 为 Jackson 默认写法（P0 只保 JSON 的稳定输出）
 * @param contentType      响应 Content-Type（application/json 或 application/yaml）
 * @param filename         附件名（Content-Disposition 用，openapi.json / openapi.yaml）
 * @param blockedLossCount 导出损失中 severity=blocked 的条目数；大于 0 时置
 *                         {@code X-Specferry-Export-Warnings} 响应头（P0 简化，仅报数量）
 */
public record OpenApiExportFile(String body, String contentType, String filename, int blockedLossCount) {
}
