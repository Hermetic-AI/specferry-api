/**
 * Git 双向同步的绑定、计划与确认协议类型（docs/01 §5「同步协议与恢复」）。
 *
 * <p>协议围绕 {@link io.specferry.core.model.sync.SyncBinding} 展开：绑定保存上次确认的基线
 * {@code (baseRev, baseRoot)} 与代次 {@code generation}；{@code plan} 冻结远端水位 R 并返回 B→R
 * 差量与防漂移 {@code planToken}；{@code applySync} 以 {@code runId} 为幂等键在单事务内落库并
 * 独立计算结果摘要；{@code ack} 确认后推进基线并递增代次。基线漂移（代次、令牌或基线不符）
 * 统一抛 {@link io.specferry.core.model.sync.SyncConflictException}。
 */
package io.specferry.core.model.sync;
