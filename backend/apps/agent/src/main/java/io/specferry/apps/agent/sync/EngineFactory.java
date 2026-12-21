package io.specferry.apps.agent.sync;

import io.specferry.apps.agent.server.AgentServerClient;

import java.util.Objects;

/**
 * 同步引擎工厂（CLI 与引擎实现之间的接缝）。
 *
 * <p>装配 {@link RealSyncEngine}（构造函数注入客户端），CLI 侧无需改动。
 * 亦可用 {@code java.util.ServiceLoader} 注册提供者后在此替换装配方式。
 */
public final class EngineFactory {

    private EngineFactory() {
    }

    /**
     * 构造真实同步引擎（docs/01 §5 客户端侧）。
     *
     * @param client 服务端客户端（引擎经它执行 plan/apply/ack）
     * @return 同步引擎实例
     */
    public static SyncEngine create(AgentServerClient client) {
        Objects.requireNonNull(client, "client must not be null");
        return new RealSyncEngine(client);
    }
}
