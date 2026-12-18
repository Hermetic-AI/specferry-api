package io.specferry.core.runner;

import java.util.Set;

/**
 * 协议提供方。签名来自 docs/02 §2。
 *
 * <p>协议声明能力，不能自行获取文件与网络权限；所有受策略约束的资源经 {@link ExecutionPorts} 取得。
 */
public interface ProtocolProvider {

    /** 协议提供方的稳定 ID，与 IR 的 {@code protocol} 判别字段对应（http、sse、ws、mcp、a2a）。 */
    String id();

    /** 该协议支持的能力集合，供 Bridge 暴露与界面选择。 */
    Set<String> capabilities();

    /**
     * 按不可变计划启动一次运行。
     *
     * <p>生产者从订阅后才开始发事件，序号单调，终态只能出现一次。
     */
    RunHandle start(RunPlan immutablePlan, ExecutionPorts ports);
}
