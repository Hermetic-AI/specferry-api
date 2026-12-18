package io.specferry.apps.server.api.dto;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 计划差量中的单对象变更（docs/01 §5「预览」）。
 *
 * <p>{@code payload} 为扁平形态的完整对象（外层固定键与 payload 平铺同一层）；墓碑变更
 * {@code deleted=true} 且 {@code payload=null}。
 *
 * @param objectId 对象身份
 * @param kind     对象种类
 * @param parentId 父目录 ID，根目录为 null
 * @param orderKey 同级排序键
 * @param deleted  是否为墓碑变更
 * @param digest   最新版本摘要（64 位十六进制；墓碑为墓碑摘要）
 * @param payload  扁平形态的完整对象；墓碑为 null
 */
public record SyncPlanChangeDto(
        String objectId,
        String kind,
        String parentId,
        String orderKey,
        boolean deleted,
        String digest,
        JsonNode payload) {
}
