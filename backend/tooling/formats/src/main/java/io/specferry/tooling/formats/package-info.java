/**
 * 格式转换：FormatCodec 双向实现（docs/03 §3 转换管道）。
 *
 * <p><b>已实现（P0）</b>：
 * <ul>
 *   <li><b>OpenAPI 3.x</b>：{@code probe → decode → encode}，JSON 与 YAML 双形态，
 *       无法表达的部分（webhooks、外链 $ref 等）以 {@link io.specferry.tooling.formats.ImportLoss}
 *       条目如实上报，门面为 {@link io.specferry.tooling.formats.OpenApiCodec}；</li>
 *   <li><b>cURL</b>：单请求双向转换（docs/03 §3.1「cURL · P0」）。按 shell 方言
 *       （POSIX / PowerShell，见 {@link io.specferry.tooling.formats.CurlDialect}）独立分词
 *       （{@link io.specferry.tooling.formats.ShellTokenizer}）与转义；
 *       {@link io.specferry.tooling.formats.CurlCodec#parse} 绝不执行命令、绝不展开变量插值、
 *       绝不读取 {@code @file}，密钥替换为占位符，未知选项等按损失清单阻断上报；
 *       {@link io.specferry.tooling.formats.CurlCodec#render} 产出确定性的 curl.exe 单请求文本。</li>
 * </ul>
 *
 * <p><b>后续接入</b>：Postman、Swagger 2.0、HAR、Bruno、YApi 等其余格式按 docs/03 §3.1
 * 能力矩阵在独立工单中补充；多格式稳定后再抽取统一 FormatCodec SPI，
 * {@link io.specferry.tooling.formats.OpenApiCodec} 与 {@link io.specferry.tooling.formats.CurlCodec}
 * 保持入口签名不变。
 *
 * <p>本包只依赖 core:model 与 Jackson（databind + dataformat-yaml），禁止引用 Spring。
 */
package io.specferry.tooling.formats;
