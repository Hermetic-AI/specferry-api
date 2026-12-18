package io.specferry.core.runner;

import java.time.Clock;
import java.util.function.BooleanSupplier;

/**
 * 执行端口。向协议提供方提供受策略约束的网络、时钟、取消、密钥注入和进程句柄（docs/02 §2）。
 *
 * <p>最终 URL 在所有插值和脚本之后检查：按 origin、项目、环境限制主机、IP 段、端口与协议，
 * localhost 和私网须本机明确授权。网络、密钥注入与进程句柄三项随对应工单补充方法，此处先固定时钟与取消。
 */
public interface ExecutionPorts {

    /** 运行使用的时钟。点发送即冻结，保证同一请求内动态函数只求值一次。 */
    Clock clock();

    /** 取消信号；为 true 后提供方须立即停止读取并释放资源。 */
    BooleanSupplier cancellation();
}
