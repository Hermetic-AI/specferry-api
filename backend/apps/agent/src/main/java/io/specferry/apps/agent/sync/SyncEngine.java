package io.specferry.apps.agent.sync;

import java.nio.file.Path;

/**
 * 本机同步引擎（docs/01 §5 同步协议的客户端侧）。
 *
 * <p>实现方职责：扫描工作区 → plan（冻结远端水位 R 与差量）→ 以基线 B、本地 H、远端 R 做三方合并 →
 * 冲突则落报告并终止（CONFLICTS）；无冲突则构建候选提交 C（隔离 worktree）、apply（runId 幂等）、
 * 核对服务端根摘要、ff-only 快进、ack 推进基线。全程不把凭据或工作区路径写进报告。
 */
public interface SyncEngine {

    /**
     * 对工作区执行一次完整同步。
     *
     * @param workspaceDir 本地工作区根目录（含 specferry.yaml 与 .specferry/local/）
     * @param options      执行选项
     */
    SyncReport sync(Path workspaceDir, EngineOptions options);
}
