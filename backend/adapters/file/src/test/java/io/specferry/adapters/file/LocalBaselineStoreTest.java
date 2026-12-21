package io.specferry.adapters.file;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.ObjectId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link LocalBaselineStore} 测试：{@link TempDir} 真实本机目录。
 *
 * <p>覆盖：save/load 往返（含中文 payload）、缺文件返回空、损坏 JSON 与非法 ID/结构抛
 * IOException（信息含文件路径）、原子性痕迹（save 完成后不留临时文件）、重复保存覆盖。
 */
class LocalBaselineStoreTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String OP_ID = "c3d4e5f6-a7b8-4990-8bcd-f6a708192a4b";
    private static final String OP_ID_2 = "d4e5f6a7-b8c9-4aab-9def-a7b8092a3b5c";

    @TempDir
    Path tempDir;

    @Test
    void saveLoad_roundTripsChinesePayloads() throws IOException {
        LocalBaselineStore store = store();
        Map<ObjectId, ObjectNode> payloads = new LinkedHashMap<>();
        payloads.put(id(OP_ID), flatOperation(OP_ID, "查询订单"));
        payloads.put(id(OP_ID_2), flatOperation(OP_ID_2, "取消订单"));
        BaselineSnapshot snapshot = new BaselineSnapshot(3, 41, payloads);

        store.save(snapshot);

        assertThat(store.load()).contains(snapshot);
    }

    @Test
    void load_missingFileReturnsEmpty() throws IOException {
        assertThat(store().load()).isEmpty();
    }

    @Test
    void load_corruptJsonThrowsWithPath() throws IOException {
        LocalBaselineStore store = store();
        Files.writeString(storeDir().resolve(LocalBaselineStore.BASELINE_FILE),
                "{broken", StandardCharsets.UTF_8);

        assertThatThrownBy(store::load)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("baseline.json")
                .cause()
                .isNotNull();
    }

    @Test
    void load_rejectsNonUuidPayloadKey() throws IOException {
        LocalBaselineStore store = store();
        writeBaseline("{\"baseRev\": 1, \"generation\": 2, \"payloads\": {\"not-a-uuid\": {}}}");

        assertThatThrownBy(store::load)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("not-a-uuid");
    }

    @Test
    void load_rejectsNonObjectPayloadValue() throws IOException {
        LocalBaselineStore store = store();
        writeBaseline("{\"baseRev\": 1, \"generation\": 2, \"payloads\": {\"" + OP_ID + "\": \"文本\"}}");

        assertThatThrownBy(store::load)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("payload 必须是 JSON 对象");
    }

    @Test
    void load_rejectsMissingOrNegativeCursor() throws IOException {
        LocalBaselineStore store = store();
        writeBaseline("{\"baseRev\": -1, \"generation\": 2, \"payloads\": {}}");

        assertThatThrownBy(store::load)
                .isInstanceOf(IOException.class)
                .hasMessageContaining("baseRev");
    }

    @Test
    void save_overwritesAndLeavesNoTempFiles() throws IOException {
        LocalBaselineStore store = store();
        store.save(new BaselineSnapshot(1, 5, Map.of(id(OP_ID), flatOperation(OP_ID, "查询订单"))));

        store.save(new BaselineSnapshot(2, 9, Map.of(id(OP_ID), flatOperation(OP_ID, "改价查询"))));

        BaselineSnapshot loaded = store.load().orElseThrow();
        assertThat(loaded.generation()).isEqualTo(2);
        assertThat(loaded.baseRev()).isEqualTo(9);
        assertThat(loaded.payloads().get(id(OP_ID)).get("manual").get("summary").asText())
                .isEqualTo("改价查询");
        // 原子写不残留临时文件：目录里只有完整 baseline.json（docs/01 §3 同卷替换）
        try (Stream<Path> entries = Files.list(storeDir())) {
            List<String> names = entries.map(path -> path.getFileName().toString())
                    .map(name -> name.contains(".tmp") ? "TEMP-LEFTOVER" : name)
                    .collect(Collectors.toList());
            assertThat(names).containsExactly("baseline.json");
        }
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private LocalBaselineStore store() throws IOException {
        return new LocalBaselineStore(storeDir());
    }

    private Path storeDir() throws IOException {
        Path local = tempDir.resolve(".specferry").resolve("local");
        Files.createDirectories(local);
        return local;
    }

    private static ObjectId id(String value) {
        return ObjectId.of(value);
    }

    /** 扁平形态对象 JSON（外层五键 + payload 平铺，docs/01 §2）。 */
    private static ObjectNode flatOperation(String objectId, String summary) {
        ObjectNode flat = MAPPER.createObjectNode();
        flat.put("irVersion", 1);
        flat.put("id", objectId);
        flat.put("kind", "operation");
        flat.putNull("parentId");
        flat.put("orderKey", "a100");
        flat.put("name", "get-order");
        flat.putObject("manual").put("summary", summary);
        return flat;
    }

    private void writeBaseline(String json) throws IOException {
        Files.writeString(storeDir().resolve(LocalBaselineStore.BASELINE_FILE), json,
                StandardCharsets.UTF_8);
    }
}
