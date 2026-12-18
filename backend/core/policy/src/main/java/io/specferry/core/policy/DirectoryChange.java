package io.specferry.core.policy;

import java.util.Map;
import java.util.Objects;

/**
 * 目录差量变更。公司发行版按稳定目录 ID 同步组，先预览再应用；部分同步失败不触发全员停用，禁止同邮箱自动合并（docs/04 §3）。
 *
 * @param type       变更类型
 * @param externalId 目录内的稳定 ID
 * @param kind       user 或 group
 * @param parentId   组成员变更所属的组，否则为 null
 * @param attributes 展示名、邮箱等属性；只用于展示与匹配预览
 */
public record DirectoryChange(
        Type type, String externalId, String kind, String parentId, Map<String, String> attributes) {

    /** 变更类型。 */
    public enum Type { UPSERT, DELETE }

    public DirectoryChange {
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(externalId, "externalId must not be null");
        Objects.requireNonNull(kind, "kind must not be null");
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
    }
}
