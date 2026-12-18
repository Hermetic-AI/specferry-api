/**
 * HTTP 适配（docs/02 §2.2「HTTP、WebSocket、SSE」）。
 *
 * <p>承载调试执行内核的 HTTP 传输：{@link io.specferry.adapters.http.HttpProtocolProvider}
 * 把冻结的请求模板（method/url/headers/query/body，支持重复查询键与重复头）装配为 OkHttp 调用；
 * {@link io.specferry.adapters.http.HttpRunHandle} 把全过程拆成单调序号的事件流
 * （resolved → headers → body.chunk → warning? → terminal），终态恰出现一次，
 * HTTP 4xx/5xx 属正常响应而非传输失败。
 *
 * <p>职责边界：本包只做传输与观测——变量插值与脱敏属 Agent 本机与上层职责（docs/02 §2.1）；
 * 响应体仅预览（默认 2 MiB），超出即发 warning 并停止读取，不落盘、不解压大文件。
 * 请求模板的 JSON 约定见 {@link io.specferry.adapters.http.HttpProtocolProvider} 类注释；
 * 超时映射：connectTimeout → 连接超时、streamIdleTimeout → 读空闲超时、requestTimeout → 整次调用超时。
 */
package io.specferry.adapters.http;
