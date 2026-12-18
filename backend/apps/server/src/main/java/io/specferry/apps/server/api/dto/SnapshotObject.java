package io.specferry.apps.server.api.dto;

import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 快照中的单个对象：内容与摘要属于同一版本。
 *
 * @param digest 对象完整摘要（64 位十六进制，与写入版本时 {@code ObjectDigest.full} 同口径）
 * @param object 完整扁平 IR 对象：外层五键与 payload 字段平铺在同一层
 */
public record SnapshotObject(String digest, ObjectNode object) {
}
