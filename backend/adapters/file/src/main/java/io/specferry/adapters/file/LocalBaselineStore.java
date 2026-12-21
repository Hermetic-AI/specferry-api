package io.specferry.adapters.file;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.ObjectId;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 本地基线快照存取（docs/01 §3「.specferry/local/ 绑定游标、索引与恢复日志」）。
 *
 * <p>{@code baseline.json} 记录「工作树内容 = 平台哪个游标」，写入走
 * {@link AtomicFiles}（临时文件 + fsync + 同卷原子替换）：save 中断或替换失败不会留下半成品，
 * 读者看到的要么是上一份完整基线，要么是新基线。文件内容为
 * {@code {baseRev, generation, payloads}}（键字典序），{@code payloads} 以对象 ID 为键、
 * 值为扁平形态 JSON（docs/01 §2，与文件/API 同构）。
 *
 * <p>本类不可变，实例可并发复用；并发 save 的互斥由调用方保证。
 */
public final class LocalBaselineStore {

    /** 基线文件名（位于本机目录内）。 */
    static final String BASELINE_FILE = "baseline.json";

    private static final String KEY_BASE_REV = "baseRev";
    private static final String KEY_GENERATION = "generation";
    private static final String KEY_PAYLOADS = "payloads";

    private final Path file;

    /**
     * 构造基线存取。
     *
     * @param localDir 本机目录（通常为 {@code IrFileStore#localDir()}）；必须已存在且为目录
     */
    public LocalBaselineStore(Path localDir) {
        Objects.requireNonNull(localDir, "localDir must not be null");
        Path normalized = localDir.toAbsolutePath().normalize();
        if (!Files.isDirectory(normalized)) {
            throw new IllegalArgumentException("localDir 必须是已存在的目录: " + localDir);
        }
        this.file = normalized.resolve(BASELINE_FILE);
    }

    /**
     * 原子保存基线快照：临时文件写完 fsync 后同卷替换；中断或失败保留上一份完整基线。
     *
     * @param snapshot 基线快照
     * @throws IOException 序列化或写入失败（原有基线保持不变）
     */
    public void save(BaselineSnapshot snapshot) throws IOException {
        Objects.requireNonNull(snapshot, "snapshot must not be null");
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.put(KEY_BASE_REV, snapshot.baseRev());
        root.put(KEY_GENERATION, snapshot.generation());
        ObjectNode payloads = root.putObject(KEY_PAYLOADS);
        snapshot.payloads().forEach((objectId, payload) -> payloads.set(objectId.value(), payload));
        LocalJson.writeAtomic(file, root);
    }

    /**
     * 读取基线快照。
     *
     * @return 基线快照；文件不存在返回空
     * @throws IOException JSON 损坏、结构不符或对象 ID 非法（信息含文件路径，cause 保留）
     */
    public Optional<BaselineSnapshot> load() throws IOException {
        JsonNode root = LocalJson.readOrNull(file);
        if (root == null) {
            return Optional.empty();
        }
        long baseRev = requireLong(root, KEY_BASE_REV);
        long generation = requireLong(root, KEY_GENERATION);
        JsonNode payloads = root.get(KEY_PAYLOADS);
        if (payloads == null || !payloads.isObject()) {
            throw new IOException("字段 " + KEY_PAYLOADS + " 必须是对象: " + file);
        }
        Map<ObjectId, ObjectNode> map = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : payloads.properties()) {
            ObjectNode payload = entry.getValue() != null && entry.getValue().isObject()
                    ? (ObjectNode) entry.getValue() : null;
            if (payload == null) {
                throw new IOException("基线对象 " + entry.getKey() + " 的 payload 必须是 JSON 对象: " + file);
            }
            try {
                map.put(ObjectId.of(entry.getKey()), payload);
            } catch (IllegalArgumentException e) {
                throw new IOException("基线存在非法对象 ID: " + entry.getKey() + "（" + file + "）", e);
            }
        }
        return Optional.of(new BaselineSnapshot(generation, baseRev, map));
    }

    /** 读取非负长整数字段，缺失或类型不符抛 IOException。 */
    private long requireLong(JsonNode node, String field) throws IOException {
        JsonNode value = node.get(field);
        if (value == null || !value.canConvertToLong() || value.longValue() < 0) {
            throw new IOException("字段 " + field + " 必须是非负整数: " + file);
        }
        return value.longValue();
    }
}
