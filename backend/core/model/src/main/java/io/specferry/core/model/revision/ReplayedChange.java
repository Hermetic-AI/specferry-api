package io.specferry.core.model.revision;

import io.specferry.core.model.Sha256Digest;

/**
 * 幂等重查结果：同一 (主体, 幂等键) 此前提交过的 revision、当时的请求摘要与根摘要。
 *
 * <p>调用方用它实现「同键同体返回原 revision，同键异体 409」（docs/01 §4）。
 *
 * @param rev       已提交（或已回执）的 revision
 * @param inputHash 当时的请求摘要
 * @param rootHash  当时的根摘要；历史数据或旧构造可能为空，调用方可回退到当前水位
 */
public record ReplayedChange(long rev, Sha256Digest inputHash, Sha256Digest rootHash) {

    /** 兼容旧调用：仅提供 rev 与请求摘要时根摘要为空。 */
    public ReplayedChange(long rev, Sha256Digest inputHash) {
        this(rev, inputHash, null);
    }
}
