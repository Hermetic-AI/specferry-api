package io.specferry.core.model.revision;

import io.specferry.core.model.Sha256Digest;

/**
 * 变更提交结果。
 *
 * @param rev    生效（或重放）的 revision
 * @param rootHash 提交后的根摘要
 * @param replay 是否为幂等重放：true 表示本次没有产生新版本
 */
public record ChangeResult(long rev, Sha256Digest rootHash, boolean replay) {
}
