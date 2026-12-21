package io.specferry.adapters.file;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.InvalidIrException;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.IrObjectMapper;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 工作区文件仓（docs/01 §3「Git 目录约定」）：规范 YAML 的扫描、落盘、删除与工作区元数据读写。
 *
 * <h2>目录布局</h2>
 *
 * <pre>{@code
 * <root>/
 *   specferry.yaml                        # {formatVersion: 1, projectId: "<uuid>"}
 *   apis/<父目录链>/<folder自身slug>/_folder.yaml   # folder 对象（写在它拥有的目录）
 *   apis/<父目录链>/<slug>-<短8>.yaml     # operation；目录链 = 父 folder 的 name slug 逐级
 *   schemas|environments|examples|tests|scenarios|docs/<slug>-<短8>.yaml
 *   .specferry/local/workspace.json       # lineId/ref/subdir（本机绑定，gitignore 忽略）
 * }</pre>
 *
 * <p>文件名 = 对象内容派生 slug + ObjectId 前 8 位（短 8），跨 materialize 稳定；scan 时身份只从
 * 文件内容 envelope 重建，文件名与目录不参与身份（docs/01 §2「移动保留 ID」）。
 *
 * <h2>P0 边界</h2>
 *
 * <ul>
 *   <li><b>无目录继承语义</b>：父 folder 缺失（不在本集合）或父级不是 folder 时，目录链退化到
 *       该 kind 根目录；目录与 parentId 不一致时由调用方预览移动意图（docs/01 §3）。</li>
 *   <li><b>asset 不落地</b>：scan 跳过非 YAML 文件与 {@code .specferry/}（asset 属大附件按摘要
 *       存储，P0 由后续工单实现）；materialize 遇 asset/settings 忽略（settings 物理上在
 *       specferry.yaml，P0 由工作区流程负责）。</li>
 *   <li><b>markdown 不拆独立文件</b>：document 正文随对象 YAML 落在 {@code docs/<slug>-<短8>.yaml}，
 *       不生成伴生 {@code .md}（P0；docs/01 §2「descriptionFile 解析成 IR 正文」由上层规范化负责）。</li>
 * </ul>
 *
 * <p>{@link #materialize} 是全量覆盖写：只写出给定集合，<b>不清除未提及的既有文件</b>——
 * 工作树级清理由调用方用 git 负责（docs/01 §5）。单文件写入原子（临时文件 + fsync + 同卷替换，
 * Windows 占用重试，见 {@link AtomicFiles}）。本类不可变，实例可并发复用；并发写同一工作区
 * 的互斥由调用方保证。
 */
public final class IrFileStore {

    /** specferry.yaml 的格式版本（docs/01 §3：formatVersion、projectId）。 */
    private static final int FORMAT_VERSION = 1;

    /** 项目级元数据文件名（可提交）。 */
    private static final String PROJECT_FILE = "specferry.yaml";

    /** 本机绑定文件名（.specferry/local/workspace.json，gitignore 忽略）。 */
    private static final String WORKSPACE_FILE = "workspace.json";

    /** 本机目录前缀：整树扫描与写入都绕开（docs/01 §3「.specferry/local/ 全部忽略」）。 */
    private static final String LOCAL_DIR_NAME = ".specferry";

    /** 防御性跳过的目录：Git 内部目录不参与对象扫描。 */
    private static final String GIT_DIR_NAME = ".git";

    /** 本地目录的子路径（root/.specferry/local，绑定游标所在）。 */
    private static final Path LOCAL_RELATIVE = Path.of(LOCAL_DIR_NAME, "local");

    /** YAML 扩展名（小写比较，大小写变体也接受）。 */
    private static final String YAML_EXTENSION = ".yaml";
    private static final String YAML_EXTENSION_SHORT = ".yml";

    private static final String KEY_FORMAT_VERSION = "formatVersion";
    private static final String KEY_PROJECT_ID = "projectId";
    private static final String KEY_LINE_ID = "lineId";
    private static final String KEY_REF = "ref";
    private static final String KEY_SUBDIR = "subdir";
    private static final String KEY_IR_VERSION = "irVersion";
    private static final String KEY_ID = "id";
    private static final String KEY_KIND = "kind";
    private static final String KEY_PARENT_ID = "parentId";
    private static final String KEY_ORDER_KEY = "orderKey";

    private final Path root;

    /**
     * 构造文件仓。
     *
     * @param root 工作区根目录（Git 仓库内子目录或仓库根本身）；必须已存在且为目录
     */
    public IrFileStore(Path root) {
        Objects.requireNonNull(root, "root must not be null");
        Path normalized = root.toAbsolutePath().normalize();
        if (!Files.isDirectory(normalized)) {
            throw new IllegalArgumentException("root 必须是已存在的目录: " + root);
        }
        this.root = normalized;
    }

    /**
     * 全量扫描工作区，从每个 YAML 文件的内容 envelope 重建对象。
     *
     * <p>跳过 {@code .specferry/}（本机绑定）、{@code .git/}（防御）、非 {@code .yaml/.yml} 文件
     * （含 markdown、asset 等非对象文件，P0 asset 不落地）；根目录 {@code specferry.yaml} 是项目
     * 元数据不参与扫描。解析失败（YAML 语法、重复键、自定义标签、别名越界、envelope 非法）抛
     * {@link IOException} 且信息指明文件路径；发现重复对象 ID 拒绝（docs/01 §3「拒绝重复 ID」）。
     *
     * @return 对象 ID → 对象；空工作区返回空 map
     * @throws IOException 任一文件读取或解析失败
     */
    public Map<ObjectId, IrObject> scan() throws IOException {
        return scanWithPaths().objects();
    }

    /**
     * 全量覆盖写：为每个对象计算目标路径并原子写 YAML（扁平形态、键名字典序、两空格缩进、LF）。
     *
     * <p><b>只写出给定集合，不清除未提及的既有文件</b>——工作树级清理由调用方用 git 负责。
     * asset/settings 不落地（P0，静默忽略）；父 folder 缺失时目录链退化到该 kind 根目录
     * （P0 无目录继承语义）；同一集合内出现重复 ID 抛 {@link IllegalArgumentException}，
     * folder 链成环同样拒绝。
     *
     * @param objects 待落盘对象集合
     * @throws IOException 任一文件写入失败（已写成的文件保持原子结果，不做整体回滚）
     */
    public void materialize(Collection<IrObject> objects) throws IOException {
        Objects.requireNonNull(objects, "objects must not be null");
        Map<ObjectId, IrObject> byId = new LinkedHashMap<>();
        for (IrObject object : objects) {
            Objects.requireNonNull(object, "objects 不得包含 null 元素");
            if (byId.putIfAbsent(object.id(), object) != null) {
                throw new IllegalArgumentException("materialize 集合存在重复 id: " + object.id().value());
            }
        }
        for (IrObject object : objects) {
            Path relative = WorkspaceLayout.relativePath(object, byId);
            if (relative == null) {
                // P0：asset 按摘要存储、settings 物理上在 specferry.yaml，均不在对象树落地
                continue;
            }
            writeObject(root.resolve(relative), object);
        }
    }

    /**
     * 删除对象对应文件：scan 建索引定位（文件内容身份），找不到静默返回。
     *
     * @param objectId 待删除对象 ID
     * @throws IOException 扫描失败或文件删除失败
     */
    public void remove(ObjectId objectId) throws IOException {
        Objects.requireNonNull(objectId, "objectId must not be null");
        Path file = scanWithPaths().paths().get(objectId);
        if (file == null) {
            return;
        }
        Files.deleteIfExists(file);
    }

    /**
     * 读取项目 ID（specferry.yaml）。
     *
     * @return 项目 ID；文件不存在返回空
     * @throws IOException 文件存在但内容非法（缺 projectId、formatVersion 不支持、ID 非法）
     */
    public Optional<ObjectId> readProjectId() throws IOException {
        Path file = root.resolve(PROJECT_FILE);
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        return Optional.of(readProjectIdStrict(file));
    }

    /**
     * 写工作区元数据：{@code specferry.yaml}（projectId，可提交）+
     * {@code .specferry/local/workspace.json}（lineId/ref/subdir，本机绑定，目录自动创建）。
     *
     * @param meta 工作区元数据（projectId 必填，其余可 null，见 {@link WorkspaceMeta}）
     * @throws IOException 任一文件写入失败
     */
    public void writeWorkspaceMeta(WorkspaceMeta meta) throws IOException {
        Objects.requireNonNull(meta, "meta must not be null");
        ObjectNode project = JsonNodeFactory.instance.objectNode();
        project.put(KEY_FORMAT_VERSION, FORMAT_VERSION);
        project.put(KEY_PROJECT_ID, meta.projectId().value());
        AtomicFiles.writeAtomic(root.resolve(PROJECT_FILE),
                SafeYaml.dumpSorted(project).getBytes(StandardCharsets.UTF_8));

        ObjectNode local = JsonNodeFactory.instance.objectNode();
        putIdOrNullOrText(local, KEY_LINE_ID, meta.lineId());
        putTextOrNull(local, KEY_REF, meta.ref());
        putTextOrNull(local, KEY_SUBDIR, meta.subdir());
        LocalJson.writeAtomic(localDir().resolve(WORKSPACE_FILE), local);
    }

    /**
     * 读取工作区元数据。
     *
     * @return 元数据；{@code specferry.yaml} 或 {@code workspace.json} 任一缺失返回空
     *         （只有 specferry.yaml 而无本机绑定视为未绑定）；任一存在的文件内容非法抛 {@link IOException}
     * @throws IOException 文件存在但内容非法
     */
    public Optional<WorkspaceMeta> readWorkspaceMeta() throws IOException {
        Path projectFile = root.resolve(PROJECT_FILE);
        Path workspaceFile = localDir().resolve(WORKSPACE_FILE);
        if (!Files.exists(projectFile) || !Files.exists(workspaceFile)) {
            return Optional.empty();
        }
        ObjectId projectId = readProjectIdStrict(projectFile);
        JsonNode local = LocalJson.readOrNull(workspaceFile);
        return Optional.of(new WorkspaceMeta(projectId,
                optionalId(local, KEY_LINE_ID, workspaceFile),
                optionalText(local, KEY_REF, workspaceFile),
                optionalText(local, KEY_SUBDIR, workspaceFile)));
    }

    /**
     * 本机目录 {@code root/.specferry/local}（绑定游标所在，gitignore 忽略）；不存在则创建。
     *
     * @return 本机目录绝对路径
     * @throws java.io.UncheckedIOException 目录创建失败
     */
    public Path localDir() {
        Path local = root.resolve(LOCAL_RELATIVE);
        try {
            Files.createDirectories(local);
        } catch (IOException e) {
            throw new UncheckedIOException("创建本机目录失败: " + local, e);
        }
        return local;
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    /** 一次扫描的结果：对象表与「对象 ID → 所在文件」索引（后者供 {@link #remove} 定位）。 */
    private record ScanResult(Map<ObjectId, IrObject> objects, Map<ObjectId, Path> paths) {
    }

    /**
     * 全量扫描并附带每个对象所在文件路径；遍历顺序即目录遍历顺序，保证确定性。
     *
     * @throws IOException 遍历或解析失败（信息含文件路径）
     */
    private ScanResult scanWithPaths() throws IOException {
        Map<ObjectId, IrObject> objects = new LinkedHashMap<>();
        Map<ObjectId, Path> paths = new LinkedHashMap<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                String name = dir.getFileName() != null ? dir.getFileName().toString() : "";
                if (LOCAL_DIR_NAME.equals(name) || GIT_DIR_NAME.equals(name)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!isYaml(file) || isProjectMeta(file)) {
                    return FileVisitResult.CONTINUE;
                }
                IrObject object = parseObject(file);
                Path previous = paths.putIfAbsent(object.id(), file);
                if (previous != null) {
                    throw new IOException("发现重复对象 ID " + object.id().value()
                            + ": " + file + " 与 " + previous + "（docs/01 §3 拒绝重复 ID）");
                }
                objects.put(object.id(), object);
                return FileVisitResult.CONTINUE;
            }
        });
        return new ScanResult(objects, paths);
    }

    /** 是否为 YAML 文件（大小写变体接受；markdown 与其他附件不参与扫描）。 */
    private static boolean isYaml(Path file) {
        String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        return name.endsWith(YAML_EXTENSION) || name.endsWith(YAML_EXTENSION_SHORT);
    }

    /** 根目录 specferry.yaml 是项目元数据，不作为对象扫描。 */
    private boolean isProjectMeta(Path file) {
        return file.getParent() != null
                && file.getParent().equals(root)
                && PROJECT_FILE.equals(file.getFileName().toString());
    }

    /** 解析单个对象文件：安全 YAML → 扁平 JSON → envelope 校验；任何失败抛含路径的 IOException。 */
    private static IrObject parseObject(Path file) throws IOException {
        String content = Files.readString(file, StandardCharsets.UTF_8);
        Map<String, Object> root = SafeYaml.loadRootMapping(content, file);
        ObjectNode flat;
        try {
            flat = SafeYaml.toObjectNode(root);
            return IrObjectMapper.fromFlat(flat);
        } catch (InvalidIrException | IllegalArgumentException e) {
            throw new IOException("对象文件外层非法: " + file, e);
        }
    }

    /** 把对象写为目标路径下的规范 YAML（扁平形态 + 键名字典序，docs/01 §2/§3）。 */
    private static void writeObject(Path target, IrObject object) throws IOException {
        byte[] bytes = SafeYaml.dumpSorted(toFlat(object)).getBytes(StandardCharsets.UTF_8);
        AtomicFiles.writeAtomic(target, bytes);
    }

    /** IrObject → 扁平 JSON：payload 平铺，外层五键最后覆盖写入（防御 payload 内误含外层键）。 */
    private static ObjectNode toFlat(IrObject object) {
        ObjectNode flat = object.payload().deepCopy();
        flat.put(KEY_IR_VERSION, object.irVersion());
        flat.put(KEY_ID, object.id().value());
        flat.put(KEY_KIND, object.kind().code());
        if (object.parentId() == null) {
            flat.putNull(KEY_PARENT_ID);
        } else {
            flat.put(KEY_PARENT_ID, object.parentId().value());
        }
        flat.put(KEY_ORDER_KEY, object.orderKey());
        return flat;
    }

    /** 严格读取 specferry.yaml 的 projectId（文件必须存在，内容非法抛 IOException）。 */
    private ObjectId readProjectIdStrict(Path file) throws IOException {
        String content = Files.readString(file, StandardCharsets.UTF_8);
        Map<String, Object> fields = SafeYaml.loadRootMapping(content, file);
        Object version = fields.get(KEY_FORMAT_VERSION);
        if (version != null && !String.valueOf(version).equals(String.valueOf(FORMAT_VERSION))) {
            throw new IOException("不支持的 specferry.yaml formatVersion: " + version + "（" + file + "）");
        }
        Object value = fields.get(KEY_PROJECT_ID);
        if (!(value instanceof String projectId)) {
            throw new IOException("specferry.yaml 缺少字符串 projectId 字段: " + file);
        }
        try {
            return ObjectId.of(projectId);
        } catch (IllegalArgumentException e) {
            throw new IOException("specferry.yaml projectId 非法: " + file, e);
        }
    }

    /** 读取字符串字段，缺失/非字符串返回 null（未知扩展字段透传不校验）。 */
    private static String optionalText(JsonNode node, String field, Path file) throws IOException {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw new IOException("字段 " + field + " 必须是字符串或 null: " + file);
        }
        return value.textValue();
    }

    /** 读取 ObjectId 字段，缺失返回 null，非法抛 IOException。 */
    private static ObjectId optionalId(JsonNode node, String field, Path file) throws IOException {
        String text = optionalText(node, field, file);
        if (text == null) {
            return null;
        }
        try {
            return ObjectId.of(text);
        } catch (IllegalArgumentException e) {
            throw new IOException("字段 " + field + " 不是合法对象 ID: " + file, e);
        }
    }

    /** 写 ObjectId 或 null 字段。 */
    private static void putIdOrNullOrText(ObjectNode node, String field, ObjectId value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value.value());
        }
    }

    /** 写字符串或 null 字段。 */
    private static void putTextOrNull(ObjectNode node, String field, String value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }
}
