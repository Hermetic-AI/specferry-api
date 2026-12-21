package io.specferry.adapters.file;

import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 本机 JSON 元数据读写（{@code .specferry/local/workspace.json} 与 {@code baseline.json}）。
 *
 * <p>这些文件是本机元数据而非提交物：两空格缩进、LF 美化输出（与 YAML 观感一致），
 * 顶层键由调用方按字典序插入；写入复用 {@link AtomicFiles}（临时文件 + fsync + 同卷原子替换，
 * docs/01 §3）。解析失败（语法损坏、根不是对象）抛携带文件路径的 {@link IOException}。
 *
 * <p>无状态，可并发复用。
 */
final class LocalJson {

    /** 缩进空格数：与 YAML 输出一致的观感（docs/01 §3「两空格缩进」）。 */
    private static final String INDENT = "  ";

    /** 换行符：元数据文件也强制 LF，避免 Windows 平台默认 CRLF。 */
    private static final String LINE_FEED = "\n";

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .setDefaultPrettyPrinter(prettyPrinter());

    private LocalJson() {
    }

    /**
     * 把 JSON 对象原子写入目标路径（目录自动创建、临时文件 + fsync + 原子替换）。
     *
     * @param target 目标文件
     * @param node   内容（顶层键序由调用方按字典序插入）
     * @throws IOException 序列化或写入失败
     */
    static void writeAtomic(Path target, ObjectNode node) throws IOException {
        byte[] bytes;
        try {
            bytes = MAPPER.writeValueAsBytes(node);
        } catch (IOException e) {
            throw new IOException("JSON 序列化失败: " + target, e);
        }
        AtomicFiles.writeAtomic(target, bytes);
    }

    /**
     * 读取 JSON 文件为树；文件不存在返回 null。
     *
     * @param file 目标文件
     * @return 树节点；文件不存在为 null
     * @throws IOException JSON 损坏（信息含文件路径，cause 保留）或根不是对象
     */
    static JsonNode readOrNull(Path file) throws IOException {
        if (!Files.exists(file)) {
            return null;
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(file.toFile());
        } catch (IOException e) {
            throw new IOException("JSON 解析失败: " + file, e);
        }
        if (root == null || !root.isObject()) {
            throw new IOException("JSON 根节点必须是对象: " + file);
        }
        return root;
    }

    /** 两空格缩进 + LF 的打印机（默认缩进用平台换行，Windows 会变成 CRLF，这里显式固定）。 */
    private static DefaultPrettyPrinter prettyPrinter() {
        DefaultIndenter indenter = new DefaultIndenter(INDENT, LINE_FEED);
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter();
        printer.indentObjectsWith(indenter);
        printer.indentArraysWith(indenter);
        return printer;
    }
}
