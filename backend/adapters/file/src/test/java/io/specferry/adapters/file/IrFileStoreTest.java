package io.specferry.adapters.file;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link IrFileStore} 测试：全部用 {@link TempDir} 真实目录。
 *
 * <p>覆盖：工作区元数据往返与 specferry.yaml 内容、materialize→scan 往返（operation 中文 summary、
 * schema、document、folder 两层）、YAML 键字典序/两空格缩进/LF、scan 拒绝（重复键、自定义标签、
 * 别名炸弹、重复 ID、语法损坏、envelope 非法）、覆盖写与删除、父 folder 缺失退化、slug 规则
 * （中文、特殊字符、40 截断、同名不同 ID、跨 materialize 稳定）、空目录与空集合。
 */
class IrFileStoreTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 夹具 ID 全部为规范小写 UUID v4（ObjectId 校验版本位）。 */
    private static final String PROJECT_ID = "114c65a9-e826-4240-be44-10a729b04e17";
    private static final String LINE_ID = "95899cd0-0335-4550-8827-02c77453b220";
    private static final String FOLDER_ORDER_ID = "2b3c4d5e-6f70-4b8c-9d0e-1f2a3b4c5d6e";
    private static final String FOLDER_SALES_ID = "1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d";
    private static final String FOLDER_SERVICE_ID = "3c4d5e6f-7081-4c9d-af1f-2a3b4c5d6e7f";
    private static final String OP_ID = "c3d4e5f6-a7b8-4990-8bcd-f6a708192a4b";
    private static final String OP_ID_2 = "d4e5f6a7-b8c9-4aab-9def-a7b8092a3b5c";
    private static final String OP_ID_3 = "a7b8c9d0-e1f2-4c3d-b123-4567890abcde";
    private static final String OP_ORPHAN_ID = "4d5e6f70-8192-4def-b123-5a6b7c8d9e0f";
    private static final String SCHEMA_ID = "e5f6a7b8-c9d0-4bcc-bf2e-a3b4c5d6e7f8";
    private static final String DOC_ID = "f6a7b8c9-d0e1-4dde-b012-a4b5c6d7e8f9";
    private static final String ASSET_ID = "5e6f7081-92a3-4e01-8234-6b7c8d9e0f1a";
    private static final String SETTINGS_ID = "6f708192-a3b4-4f12-9345-7c8d9e0f1a2b";

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 工作区元数据
    // ------------------------------------------------------------------

    @Test
    void workspaceMeta_roundTripsThroughTwoFiles() throws IOException {
        IrFileStore store = store();
        WorkspaceMeta meta = new WorkspaceMeta(id(PROJECT_ID), id(LINE_ID), "main", "orders");

        store.writeWorkspaceMeta(meta);

        assertThat(store.readWorkspaceMeta()).contains(meta);
        // 本机绑定文件落在 .specferry/local/（localDir 自动创建），项目文件落在根目录（docs/01 §3）
        assertThat(tempDir.resolve("specferry.yaml")).exists();
        Path workspaceJson = tempDir.resolve(".specferry").resolve("local").resolve("workspace.json");
        assertThat(workspaceJson).exists();
        assertThat(Files.readString(workspaceJson, StandardCharsets.UTF_8)).doesNotContain("\r");
        assertThat(store.localDir()).isEqualTo(tempDir.resolve(".specferry").resolve("local"));
    }

    @Test
    void specferryYaml_writesSortedLfProjectMeta() throws IOException {
        IrFileStore store = store();

        store.writeWorkspaceMeta(new WorkspaceMeta(id(PROJECT_ID), id(LINE_ID), "main", "orders"));

        String yaml = readUtf8(tempDir.resolve("specferry.yaml"));
        List<String> lines = yaml.lines().collect(Collectors.toList());
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0)).isEqualTo("formatVersion: 1");
        assertThat(lines.get(1)).isEqualTo("projectId: " + PROJECT_ID);
        assertThat(yaml).doesNotContain("\r");
        assertThat(yaml).endsWith("\n");
        // specferry.yaml 是项目元数据，不作为对象扫描
        assertThat(store.scan()).isEmpty();
    }

    @Test
    void missingMeta_returnsEmptyForProjectIdAndWorkspace() throws IOException {
        IrFileStore store = store();

        assertThat(store.readProjectId()).isEmpty();
        assertThat(store.readWorkspaceMeta()).isEmpty();
    }

    @Test
    void constructor_rejectsMissingRootOrFile() {
        assertThatThrownBy(() -> new IrFileStore(tempDir.resolve("absent")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("root");
        assertThatThrownBy(() -> new IrFileStore(tempDir.resolve("specferry.yaml")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------
    // materialize → scan 往返
    // ------------------------------------------------------------------

    @Test
    void operation_roundTripsWithChineseSummaryUnderSalesFolder() throws IOException {
        IrFileStore store = store();
        IrObject sales = folder(id(FOLDER_SALES_ID), null, "a000", "销售");
        IrObject operation = operation(id(OP_ID), id(FOLDER_SALES_ID), "a100", "get-order", "查询订单");

        store.materialize(List.of(sales, operation));

        // 目录链 = 父 folder name slug；文件名 = slug-短8（docs/01 §3 样例树形态）
        Path folderFile = tempDir.resolve("apis").resolve("销售").resolve("_folder.yaml");
        Path opFile = tempDir.resolve("apis").resolve("销售").resolve("get-order-c3d4e5f6.yaml");
        assertThat(folderFile).exists();
        assertThat(opFile).exists();
        assertThat(readUtf8(opFile)).contains("summary: 查询订单");

        Map<ObjectId, IrObject> scanned = store.scan();
        assertThat(scanned).containsOnlyKeys(id(FOLDER_SALES_ID), id(OP_ID));
        assertThat(scanned.get(id(OP_ID))).isEqualTo(operation);
        assertThat(scanned.get(id(FOLDER_SALES_ID))).isEqualTo(sales);
    }

    @Test
    void schemaAndDocument_roundTripInOwnDirectories() throws IOException {
        IrFileStore store = store();
        ObjectNode schemaPayload = MAPPER.createObjectNode();
        schemaPayload.put("name", "订单模型");
        schemaPayload.put("dialect", "json-schema-2020-12");
        schemaPayload.putObject("schema").put("type", "object");
        IrObject schema = IrObject.of(ObjectKind.SCHEMA, id(SCHEMA_ID), null, "b000", schemaPayload);
        ObjectNode docPayload = MAPPER.createObjectNode();
        docPayload.put("title", "快速入门");
        docPayload.put("body", "正文");
        IrObject document = IrObject.of(ObjectKind.DOCUMENT, id(DOC_ID), null, "b100", docPayload);

        store.materialize(List.of(schema, document));

        assertThat(tempDir.resolve("schemas").resolve("订单模型-e5f6a7b8.yaml")).exists();
        assertThat(tempDir.resolve("docs").resolve("快速入门-f6a7b8c9.yaml")).exists();

        Map<ObjectId, IrObject> scanned = store.scan();
        assertThat(scanned.get(id(SCHEMA_ID))).isEqualTo(schema);
        assertThat(scanned.get(id(DOC_ID))).isEqualTo(document);
    }

    @Test
    void folderHierarchy_twoLevelsChainDirectorySlugs() throws IOException {
        IrFileStore store = store();
        IrObject root = folder(id(FOLDER_ORDER_ID), null, "a000", "订单");
        IrObject sales = folder(id(FOLDER_SALES_ID), id(FOLDER_ORDER_ID), "a010", "销售");
        IrObject service = folder(id(FOLDER_SERVICE_ID), id(FOLDER_SALES_ID), "a020", "售后");
        IrObject operation = operation(id(OP_ID), id(FOLDER_SERVICE_ID), "a100", "get-order", "查询订单");

        store.materialize(List.of(root, sales, service, operation));

        Path apis = tempDir.resolve("apis");
        // folder 写在它拥有的目录：根 folder → apis/订单/，子 folder 逐级下钻
        assertThat(apis.resolve("订单").resolve("_folder.yaml")).exists();
        assertThat(apis.resolve("订单").resolve("销售").resolve("_folder.yaml")).exists();
        assertThat(apis.resolve("订单").resolve("销售").resolve("售后").resolve("_folder.yaml")).exists();
        assertThat(apis.resolve("订单").resolve("销售").resolve("售后").resolve("get-order-c3d4e5f6.yaml"))
                .exists();

        assertThat(store.scan()).containsOnlyKeys(
                id(FOLDER_ORDER_ID), id(FOLDER_SALES_ID), id(FOLDER_SERVICE_ID), id(OP_ID));
    }

    @Test
    void yamlOutput_isKeySortedTwoSpaceIndentLf() throws IOException {
        IrFileStore store = store();
        IrObject sales = folder(id(FOLDER_SALES_ID), null, "a000", "销售");
        IrObject operation = operation(id(OP_ID), id(FOLDER_SALES_ID), "a100", "get-order", "查询订单");

        store.materialize(List.of(sales, operation));
        String yaml = readUtf8(tempDir.resolve("apis").resolve("销售").resolve("get-order-c3d4e5f6.yaml"));

        // docs/01 §3：输出键序固定、两空格缩进；提交 eol=lf，不得出现 CRLF
        assertThat(yaml).doesNotContain("\r");
        assertThat(yaml).endsWith("\n");
        List<String> order = List.of("contract:", "id:", "irVersion:", "kind:", "manual:",
                "name:", "orderKey:", "parentId:", "protocol:");
        assertThat(indicesInOrder(yaml, order)).isTrue();
        assertThat(yaml).contains("  method: GET");
        assertThat(yaml).contains("  path: /orders/{id}");
        assertThat(yaml).contains("  summary: 查询订单");
    }

    // ------------------------------------------------------------------
    // scan 跳过与拒绝
    // ------------------------------------------------------------------

    @Test
    void scan_skipsLocalDirGitDirAndNonYaml() throws IOException {
        IrFileStore store = store();
        store.materialize(List.of(operation(id(OP_ID), null, "a100", "get-order", "查询订单")));
        // .specferry/local 内即使有损坏 YAML 也整树跳过；.git 防御跳过；markdown/txt 非对象
        writeUtf8(tempDir.resolve(".specferry").resolve("local").resolve("broken.yaml"), "key: {unclosed");
        writeUtf8(tempDir.resolve(".git").resolve("refs").resolve("x.yaml"), flatYaml(SETTINGS_ID, "settings", "s"));
        writeUtf8(tempDir.resolve("README.md"), "# 不是对象");
        writeUtf8(tempDir.resolve("apis").resolve("notes.txt"), "文本");

        Map<ObjectId, IrObject> scanned = store.scan();

        assertThat(scanned).containsOnlyKeys(id(OP_ID));
    }

    @Test
    void emptyWorkspace_scanReturnsEmptyAndMaterializeWritesNothing() throws IOException {
        IrFileStore store = store();

        assertThat(store.scan()).isEmpty();

        store.materialize(List.of());

        assertThat(allFiles(tempDir)).isEmpty();
    }

    @Test
    void materialize_ignoresAssetAndSettingsObjects() throws IOException {
        IrFileStore store = store();
        ObjectNode assetPayload = MAPPER.createObjectNode();
        assetPayload.put("mediaType", "image/png");
        ObjectNode settingsPayload = MAPPER.createObjectNode();
        settingsPayload.put("defaultTimeoutMs", 15000);

        // P0：asset 按内容摘要存储、settings 物理上在 specferry.yaml，均不在对象树落地
        store.materialize(List.of(
                IrObject.of(ObjectKind.ASSET, id(ASSET_ID), null, "c000", assetPayload),
                IrObject.of(ObjectKind.SETTINGS, id(SETTINGS_ID), null, "c100", settingsPayload)));

        assertThat(allFiles(tempDir)).isEmpty();
        assertThat(store.scan()).isEmpty();
    }

    @Test
    void scan_rejectsDuplicateKeysYamlWithPath() throws IOException {
        String duplicate = flatYaml(OP_ID, "operation", "get-order") + "name: another\n";
        Path file = writeUtf8(tempDir.resolve("apis").resolve("dup.yaml"), duplicate);

        assertThatThrownBy(() -> store().scan())
                .isInstanceOf(IOException.class)
                .hasMessageContaining("dup.yaml");
        assertThat(file).exists();
    }

    @Test
    void scan_rejectsCustomTagWithPath() throws IOException {
        String tagged = flatYaml(OP_ID, "operation", "get-order")
                .replace("name: get-order", "name: !!python/object:evil.User {}");
        writeUtf8(tempDir.resolve("apis").resolve("tag.yaml"), tagged);

        assertThatThrownBy(() -> store().scan())
                .isInstanceOf(IOException.class)
                .hasMessageContaining("tag.yaml");
    }

    @Test
    void scan_rejectsAliasBombBeyondLimit() throws IOException {
        StringBuilder bomb = new StringBuilder("anchor: &a [1, 2]\n");
        for (int i = 0; i < 60; i++) {
            bomb.append("item").append(i).append(": *a\n");
        }
        writeUtf8(tempDir.resolve("apis").resolve("bomb.yaml"), bomb.toString());

        assertThatThrownBy(() -> store().scan())
                .isInstanceOf(IOException.class)
                .hasMessageContaining("bomb.yaml");
    }

    @Test
    void scan_rejectsDuplicateIdsAcrossFiles() throws IOException {
        writeUtf8(tempDir.resolve("apis").resolve("one.yaml"), flatYaml(OP_ID, "operation", "get-order"));
        writeUtf8(tempDir.resolve("schemas").resolve("two.yaml"), flatYaml(OP_ID, "schema", "order"));

        assertThatThrownBy(() -> store().scan())
                .isInstanceOf(IOException.class)
                .hasMessageContaining("重复对象 ID")
                .hasMessageContaining("one.yaml");
    }

    @Test
    void scan_rejectsMalformedYamlWithPath() throws IOException {
        writeUtf8(tempDir.resolve("apis").resolve("broken.yaml"), "id: {unclosed");

        assertThatThrownBy(() -> store().scan())
                .isInstanceOf(IOException.class)
                .hasMessageContaining("broken.yaml");
    }

    @Test
    void scan_rejectsInvalidEnvelopeWithPath() throws IOException {
        // 合法 YAML 但缺 orderKey（docs/01 §2 外层固定键），解析失败信息指明文件路径
        String invalid = flatYaml(OP_ID, "operation", "get-order").replace("orderKey: a100\n", "");
        writeUtf8(tempDir.resolve("apis").resolve("envelope.yaml"), invalid);

        assertThatThrownBy(() -> store().scan())
                .isInstanceOf(IOException.class)
                .hasMessageContaining("envelope.yaml")
                .cause()
                .isInstanceOf(io.specferry.core.model.InvalidIrException.class);
    }

    // ------------------------------------------------------------------
    // 覆盖写与删除
    // ------------------------------------------------------------------

    @Test
    void materialize_overwritesSameObjectAtomically() throws IOException {
        IrFileStore store = store();
        Path opFile = tempDir.resolve("apis").resolve("get-order-c3d4e5f6.yaml");
        store.materialize(List.of(operation(id(OP_ID), null, "a100", "get-order", "查询订单")));

        store.materialize(List.of(operation(id(OP_ID), null, "a100", "get-order", "改价查询")));

        String yaml = readUtf8(opFile);
        assertThat(yaml).contains("改价查询");
        assertThat(yaml).doesNotContain("查询订单");
        assertThat(store.scan().get(id(OP_ID)).payload().get("manual").get("summary").asText())
                .isEqualTo("改价查询");
    }

    @Test
    void remove_deletesFileAndScanLosesObject() throws IOException {
        IrFileStore store = store();
        Path opFile = tempDir.resolve("apis").resolve("get-order-c3d4e5f6.yaml");
        store.materialize(List.of(operation(id(OP_ID), null, "a100", "get-order", "查询订单")));

        store.remove(id(OP_ID));

        assertThat(opFile).doesNotExist();
        assertThat(store.scan()).isEmpty();
    }

    @Test
    void remove_unknownIdReturnsSilently() throws IOException {
        IrFileStore store = store();
        store.materialize(List.of(operation(id(OP_ID), null, "a100", "get-order", "查询订单")));

        store.remove(id(OP_ID_2));

        assertThat(tempDir.resolve("apis").resolve("get-order-c3d4e5f6.yaml")).exists();
        assertThat(store.scan()).containsOnlyKeys(id(OP_ID));
    }

    @Test
    void materialize_missingParentFolderDegradesToKindRoot() throws IOException {
        IrFileStore store = store();
        // 父 folder 不在集合内：目录链退化到 apis/ 根（P0 无目录继承语义）
        IrObject operation = operation(id(OP_ORPHAN_ID), id(FOLDER_SALES_ID), "a100", "get-order", "查询订单");

        store.materialize(List.of(operation));

        assertThat(tempDir.resolve("apis").resolve("get-order-4d5e6f70.yaml")).exists();
        assertThat(tempDir.resolve("apis").resolve("销售")).doesNotExist();
        assertThat(store.scan()).containsOnlyKeys(id(OP_ORPHAN_ID));
    }

    // ------------------------------------------------------------------
    // slug 规则
    // ------------------------------------------------------------------

    @Test
    void slug_keepsCjkAndReplacesForbiddenChars() throws IOException {
        IrFileStore store = store();
        IrObject folderObject = folder(id(FOLDER_SALES_ID), null, "a000", "销 售/部:门");

        store.materialize(List.of(folderObject));

        // 空白、/、: 全部转 -，CJK 保留（docs/01 §3 跨平台 slug）
        assertThat(tempDir.resolve("apis").resolve("销-售-部-门").resolve("_folder.yaml")).exists();
        assertThat(store.scan()).containsOnlyKeys(id(FOLDER_SALES_ID));
    }

    @Test
    void slug_truncatesLongNameAt40Chars() throws IOException {
        IrFileStore store = store();
        String longName = "目".repeat(60);

        store.materialize(List.of(folder(id(FOLDER_SALES_ID), null, "a000", longName)));

        Path directory = tempDir.resolve("apis").resolve("目".repeat(40));
        assertThat(directory.resolve("_folder.yaml")).exists();
        assertThat(directory.getFileName().toString()).hasSize(40);
    }

    @Test
    void slug_sameNameDifferentIdsAndShortIdSuffixRules() throws IOException {
        IrFileStore store = store();
        IrObject first = operation(id(OP_ID), null, "a100", "get-order", "查询订单");
        IrObject second = operation(id(OP_ID_2), null, "a101", "get-order", "查询订单");
        // slug 已以 -<短8> 结尾时不重复追加：slug get-order-a7b8c9d0 + 短8 a7b8c9d0
        IrObject suffixed = operation(id(OP_ID_3), null, "a102", "get-order-a7b8c9d0", "查询订单");

        store.materialize(List.of(first, second, suffixed));

        Path apis = tempDir.resolve("apis");
        assertThat(apis.resolve("get-order-c3d4e5f6.yaml")).exists();
        assertThat(apis.resolve("get-order-d4e5f6a7.yaml")).exists();
        assertThat(apis.resolve("get-order-a7b8c9d0.yaml")).exists();
        assertThat(store.scan()).containsOnlyKeys(id(OP_ID), id(OP_ID_2), id(OP_ID_3));
    }

    @Test
    void filename_isStableAcrossMaterializes() throws IOException {
        IrFileStore store = store();
        List<IrObject> objects = List.of(
                folder(id(FOLDER_SALES_ID), null, "a000", "销售"),
                operation(id(OP_ID), id(FOLDER_SALES_ID), "a100", "get-order", "查询订单"));
        store.materialize(objects);
        List<String> firstNames = relativeNames();

        store.materialize(objects);

        assertThat(relativeNames()).isEqualTo(firstNames);
        assertThat(relativeNames()).contains("apis/销售/_folder.yaml", "apis/销售/get-order-c3d4e5f6.yaml");
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private IrFileStore store() {
        return new IrFileStore(tempDir);
    }

    private static ObjectId id(String value) {
        return ObjectId.of(value);
    }

    private static IrObject folder(ObjectId objectId, ObjectId parentId, String orderKey, String name) {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("name", name);
        return IrObject.of(ObjectKind.FOLDER, objectId, parentId, orderKey, payload);
    }

    private static IrObject operation(ObjectId objectId, ObjectId parentId, String orderKey,
                                      String name, String summary) {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("protocol", "http");
        payload.put("name", name);
        payload.putObject("contract").put("method", "GET").put("path", "/orders/{id}");
        payload.putObject("manual").put("summary", summary);
        return IrObject.of(ObjectKind.OPERATION, objectId, parentId, orderKey, payload);
    }

    /** 扁平形态最小对象文本（无 name 字段的变体由调用方替换/删除）。 */
    private static String flatYaml(String objectId, String kind, String name) {
        return "irVersion: 1\n"
                + "id: " + objectId + "\n"
                + "kind: " + kind + "\n"
                + "parentId: null\n"
                + "orderKey: a100\n"
                + "name: " + name + "\n";
    }

    private static String readUtf8(Path path) throws IOException {
        return Files.readString(path, StandardCharsets.UTF_8);
    }

    private static Path writeUtf8(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        return Files.writeString(path, content, StandardCharsets.UTF_8);
    }

    private List<String> relativeNames() throws IOException {
        try (Stream<Path> stream = Files.walk(tempDir)) {
            return stream.filter(Files::isRegularFile)
                    .map(path -> tempDir.relativize(path).toString().replace('\\', '/'))
                    .sorted()
                    .collect(Collectors.toList());
        }
    }

    private static List<Path> allFiles(Path root) throws IOException {
        try (Stream<Path> stream = Files.walk(root)) {
            return stream.filter(Files::isRegularFile).sorted(Comparator.naturalOrder())
                    .collect(Collectors.toList());
        }
    }

    /** 断言标记按给定相对顺序出现（键名字典序检查）。 */
    private static boolean indicesInOrder(String content, List<String> markers) {
        int cursor = -1;
        for (String marker : markers) {
            int index = content.indexOf(marker);
            if (index <= cursor) {
                return false;
            }
            cursor = index;
        }
        return true;
    }
}
