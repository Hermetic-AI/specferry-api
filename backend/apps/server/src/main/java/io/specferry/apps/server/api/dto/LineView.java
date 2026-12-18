package io.specferry.apps.server.api.dto;

/**
 * 协作线视图（项目内协作线列表）。
 *
 * @param lineId   协作线 ID
 * @param name     协作线名称（如 main）
 * @param rev      当前水位 revision；从未提交为 0
 * @param rootHash 当前根摘要（64 位十六进制）；空线为 {@code sha256("[]")}
 */
public record LineView(String lineId, String name, long rev, String rootHash) {
}
