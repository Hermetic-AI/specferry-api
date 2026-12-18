/**
 * 调试执行内核。
 *
 * <p>调试器是协议客户端，无需平台内置模型或订阅云服务（docs/02）。
 * 协议提供方经 {@link io.specferry.core.runner.ProtocolProvider} 接入，传输实现放在 adapters.http / ws / sse。
 * 协议声明能力，不能自行获取文件与网络权限：网络、时钟、取消、密钥注入和进程句柄一律经
 * {@link io.specferry.core.runner.ExecutionPorts} 提供。
 */
package io.specferry.core.runner;
