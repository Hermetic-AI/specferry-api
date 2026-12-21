package io.specferry.adapters.file;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.ObjectKind;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 工作区目录布局与文件名规则（docs/01 §3「Git 目录约定」）。
 *
 * <p>文件名 = 「对象内容派生 slug + 对象 ID 短 8」+ {@code .yaml}，跨 materialize 稳定；
 * scan 时身份只从文件内容 envelope 重建，文件名与所在目录不参与身份。目录链 = 父 folder 的
 * name slug 逐级（仅限同一集合内存在的 FOLDER 祖先）；folder 对象写在它拥有的目录
 * （父目录链 + 自身 name slug）的 {@code _folder.yaml}，docs/01 §3 样例树
 * {@code apis/orders/_folder.yaml}。
 *
 * <p>P0 边界：父 folder 缺失或父级不是 folder 时目录链退化到该 kind 根目录（无目录继承语义）；
 * folder 链成环视为非法输入，抛 {@link IllegalArgumentException}。
 */
final class WorkspaceLayout {

    /** 目录（folder）对象的文件名，固定放在它拥有的目录（docs/01 §3 样例树）。 */
    static final String FOLDER_FILE_NAME = "_folder.yaml";

    /** 显示名来源字段：payload 的 name（folder/operation/schema/environment 等的名称）。 */
    private static final String NAME_FIELD = "name";

    /** 显示名来源字段：payload 的 title（document 的标题）。 */
    private static final String TITLE_FIELD = "title";

    /** slug 截断上限：跨平台文件名友好长度（docs/01 §3「路径采用跨平台 slug……加短 ID」）。 */
    private static final int SLUG_MAX_LENGTH = 40;

    /** 短 ID 长度：ObjectId 前 8 位（小写 hex，同 slug 必然区分）。 */
    private static final int SHORT_ID_LENGTH = 8;

    /** YAML 文件扩展名。 */
    private static final String YAML_EXTENSION = ".yaml";

    /** slug 中的替换占位：不可用字符统一转成它。 */
    private static final char REPLACEMENT = '-';

    /** 文件系统与 YAML 转义都敏感的字符：目录分隔符、Windows 保留字符、引号。 */
    private static final String FORBIDDEN_CHARS = "/\\:*?\"<>|";

    /** 控制字符区间上界：C0（0x00–0x1F）与 DEL/C1（0x7F–0x9F）不可进文件名，CJK 等可打印字符保留。 */
    private static final char CONTROL_RANGE_MAX = 0x9F;

    /** DEL 控制字符。 */
    private static final char DEL = 0x7F;

    /** Windows 保留设备名（大小写不敏感）：目录段命中时追加替换符，避免创建失败。 */
    private static final Set<String> WINDOWS_RESERVED = Set.of(
            "con", "prn", "aux", "nul",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9");

    private WorkspaceLayout() {
    }

    /**
     * 计算对象在工作区根下的相对路径；asset/settings 不落地返回 null（P0，调用方忽略）。
     *
     * <p>folder 对象写在它所拥有的目录：{@code apis/<父目录链>/<自身slug>/_folder.yaml}
     * （docs/01 §3 样例树 {@code apis/orders/_folder.yaml}）；其余对象写在
     * {@code <kind根>/<父目录链>/<slug>-<短8>.yaml}。
     *
     * @param object 目标对象
     * @param byId   本次 materialize 的全部对象索引（用于解析父 folder 目录链）
     * @return 相对路径（{@code /} 分隔）；不落地种类返回 null
     * @throws IllegalArgumentException folder 链成环
     */
    static Path relativePath(IrObject object, Map<ObjectId, IrObject> byId) {
        String kindRoot = kindRoot(object.kind());
        if (kindRoot == null) {
            return null;
        }
        String chain = directoryChain(object.parentId(), byId);
        String dir = kindRoot + (chain.isEmpty() ? "" : "/" + chain);
        if (object.kind() == ObjectKind.FOLDER) {
            // folder 写进自己拥有的目录：父目录链再叠加自身 name slug
            return Path.of(dir, safeDirectorySegment(slugOf(object)), FOLDER_FILE_NAME);
        }
        return Path.of(dir, fileName(object));
    }

    /** kind 对应的根目录名；asset/settings 不落地返回 null（P0：asset 按摘要存储、settings 在 specferry.yaml）。 */
    static String kindRoot(ObjectKind kind) {
        return switch (kind) {
            case FOLDER, OPERATION -> "apis";
            case SCHEMA -> "schemas";
            case ENVIRONMENT -> "environments";
            case EXAMPLE -> "examples";
            case TEST -> "tests";
            case SCENARIO -> "scenarios";
            case DOCUMENT -> "docs";
            case ASSET, SETTINGS -> null;
        };
    }

    /**
     * 对象内容文件名：{@code <slug>-<短8>.yaml}；slug 已以 {@code -<短8>} 结尾则不重复追加。
     * 同名不同 ID 因短 8 不同而文件名不同（docs/01 §3「大小写碰撞加短 ID」）。
     */
    static String fileName(IrObject object) {
        String slug = slugOf(object);
        String shortId = shortId(object.id());
        if (slug.endsWith(REPLACEMENT + shortId)) {
            return slug + YAML_EXTENSION;
        }
        return slug + REPLACEMENT + shortId + YAML_EXTENSION;
    }

    /** 对象显示名：payload 的 name，缺失时 title，再缺失退回 kind 编码（保证文件名可生成）。 */
    static String slugOf(IrObject object) {
        String name = textField(object.payload(), NAME_FIELD);
        if (name == null) {
            name = textField(object.payload(), TITLE_FIELD);
        }
        if (name == null) {
            name = object.kind().code();
        }
        return slug(name);
    }

    /**
     * 跨平台 slug（docs/01 §3）：小写；空白、控制字符与 {@link #FORBIDDEN_CHARS} 转 {@code -}；
     * 保留 CJK 与字母数字；截断 40；去掉首尾的 {@code -} 与 {@code .}（Windows 目录名限制）。
     * 结果为空或只剩点号（如输入 {@code ".."}）时返回单个 {@code -}，杜绝路径穿越。
     */
    static String slug(String raw) {
        String lowered = raw.toLowerCase(Locale.ROOT);
        StringBuilder builder = new StringBuilder(lowered.length());
        lowered.chars().forEach(current -> builder.appendCodePoint(isForbidden(current) ? REPLACEMENT : current));
        String slug = trim(builder.toString());
        if (slug.isEmpty() || slug.equals(".") || slug.equals("..")) {
            return String.valueOf(REPLACEMENT);
        }
        if (slug.length() > SLUG_MAX_LENGTH) {
            slug = trim(slug.substring(0, SLUG_MAX_LENGTH));
        }
        return slug;
    }

    /** ObjectId 前 8 位小写 hex（docs/01 §3 短 ID）。 */
    static String shortId(ObjectId id) {
        return id.value().substring(0, SHORT_ID_LENGTH);
    }

    /** 目录段加固：Windows 保留设备名追加替换符（文件名因必带短 8 后缀天然安全）。 */
    static String safeDirectorySegment(String slug) {
        if (WINDOWS_RESERVED.contains(slug)) {
            return slug + REPLACEMENT;
        }
        return slug;
    }

    /** 去掉首尾的 {@code -} 与 {@code .}。 */
    private static String trim(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && (value.charAt(start) == REPLACEMENT || value.charAt(start) == '.')) {
            start++;
        }
        while (end > start && (value.charAt(end - 1) == REPLACEMENT || value.charAt(end - 1) == '.')) {
            end--;
        }
        return value.substring(start, end);
    }

    /** 文件名不可用字符：空白与 C0 控制字符、DEL 与 C1 控制字符、目录分隔符与 Windows 保留字符。 */
    private static boolean isForbidden(int codeUnit) {
        boolean control = codeUnit <= ' '
                || (codeUnit >= DEL && codeUnit <= CONTROL_RANGE_MAX);
        return control || FORBIDDEN_CHARS.indexOf(codeUnit) >= 0;
    }

    /** payload 里的非空文本字段，缺失或非文本返回 null。 */
    private static String textField(ObjectNode payload, String field) {
        JsonNode value = payload.get(field);
        if (value == null || !value.isTextual()) {
            return null;
        }
        String text = value.textValue();
        return text == null || text.isBlank() ? null : text;
    }

    /**
     * 从 parentId 沿 FOLDER 祖先收集 name slug，外层在前（docs/01 §3 样例树 {@code apis/orders/…}）。
     * P0：祖先缺失（不在本集合）或非 folder 即停止，目录链退化到 kind 根目录；成环抛
     * {@link IllegalArgumentException}。
     */
    private static String directoryChain(ObjectId parentId, Map<ObjectId, IrObject> byId) {
        Deque<String> segments = new ArrayDeque<>();
        Set<ObjectId> visited = new HashSet<>();
        ObjectId current = parentId;
        while (current != null) {
            if (!visited.add(current)) {
                throw new IllegalArgumentException("folder 链成环: " + current.value());
            }
            IrObject parent = byId.get(current);
            if (parent == null || parent.kind() != ObjectKind.FOLDER) {
                break;
            }
            String slug = safeDirectorySegment(slugOf(parent));
            if (!slug.isEmpty()) {
                segments.addFirst(slug);
            }
            current = parent.parentId();
        }
        return String.join("/", segments);
    }
}
