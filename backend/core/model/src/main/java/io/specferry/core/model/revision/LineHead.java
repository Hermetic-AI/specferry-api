package io.specferry.core.model.revision;

import io.specferry.core.model.Sha256Digest;

/**
 * 协作线当前水位。
 *
 * @param rev      最新 revision
 * @param rootHash 最新根摘要
 */
public record LineHead(long rev, Sha256Digest rootHash) {
}
