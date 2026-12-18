package io.specferry.core.model.sync;

import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.ObjectId;

/**
 * 同步应用结果（docs/01 §5「提交」）。
 *
 * @param rev    生效（或重放）的 revision，即协议中的 V
 * @param rootHash 服务端独立计算的提交后根摘要，客户端自行比对
 * @param replay 是否为幂等重放：true 表示本次没有产生新版本
 */
public record SyncResult(long rev, Sha256Digest rootHash, boolean replay, ObjectId bindingId) {
}
