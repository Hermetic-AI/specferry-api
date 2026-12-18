package io.specferry.core.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * IR 对象与协作线的摘要计算（docs/01 §2、§4）。
 *
 * <p>对象摘要覆盖外层与全部可同步 payload，先剔除运行期易变字段再规范化取 SHA-256；
 * 根摘要对按 objectId 排序的活动对象 {@code [id,digest]} 数组规范化计算；删除写墓碑。
 */
public final class ObjectDigest {

    /** 运行期易变字段：进入摘要前从 payload 顶层剔除（运行时间、游标、Git SHA、UI 展开状态）。 */
    private static final Set<String> VOLATILE_PAYLOAD_KEYS = Set.of("runtime", "cursor", "gitSha", "ui");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Sha256Digest EMPTY_ROOT =
            Sha256Digest.of(CanonicalJson.canonicalize(MAPPER.createArrayNode()));

    private ObjectDigest() {
    }

    /** 对象完整摘要。 */
    public static Sha256Digest full(IrObject object) {
        return Sha256Digest.of(CanonicalJson.canonicalize(toDigestNode(object)));
    }

    /** 根摘要：按 objectId 升序排列活动对象的 {@code [id, digestHex]} 数组后取 SHA-256。 */
    public static Sha256Digest root(Map<ObjectId, Sha256Digest> activeObjects) {
        // 两个字段都是固定 ASCII（规范 UUID 与小写十六进制），无需构造整棵 JSON 树。
        TreeMap<String, Sha256Digest> sorted = new TreeMap<>();
        activeObjects.forEach((id, digest) -> sorted.put(id.value(), digest));
        StringBuilder json = new StringBuilder(2 + 108 * sorted.size()).append('[');
        sorted.forEach((id, digest) -> {
            if (json.length() > 1) {
                json.append(',');
            }
            json.append("[\"").append(id).append("\",\"").append(digest.toHex()).append("\"]");
        });
        return Sha256Digest.of(json.append(']').toString().getBytes(StandardCharsets.US_ASCII));
    }

    /** 墓碑摘要：删除对象版本承载的固定摘要。 */
    public static Sha256Digest tombstone() {
        ObjectNode marker = MAPPER.createObjectNode().put("deleted", true);
        return Sha256Digest.of(CanonicalJson.canonicalize(marker));
    }

    /** 空协作线的根摘要，即 {@code sha256("[]")}。 */
    public static Sha256Digest emptyRoot() {
        return EMPTY_ROOT;
    }

    /** 外层固定键 + 剔除易变字段后的 payload，组合成待摘要节点。 */
    private static ObjectNode toDigestNode(IrObject object) {
        ObjectNode combined = MAPPER.createObjectNode();
        combined.put("irVersion", object.irVersion());
        combined.put("id", object.id().value());
        combined.put("kind", object.kind().code());
        combined.put("parentId", object.parentId() == null ? null : object.parentId().value());
        combined.put("orderKey", object.orderKey());
        ObjectNode payload = object.payload().deepCopy();
        VOLATILE_PAYLOAD_KEYS.forEach(payload::remove);
        combined.setAll(payload);
        return combined;
    }
}
