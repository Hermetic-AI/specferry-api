package io.specferry.tooling.formats;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * cURL 命令双向转换门面（docs/03 §3.1 能力矩阵「cURL · P0」落地）。
 *
 * <p>入口两件事：
 * <ul>
 *   <li>{@link #parse(String, CurlDialect)}：先按 shell 方言独立分词
 *       （POSIX / PowerShell 各自实现，见 {@link ShellTokenizer}），再按 curl 语义解析
 *       flags，产出 {@link CurlCommand} + 损失清单；结构不可解析抛 {@link CurlParseException}；</li>
 *   <li>{@link #render(CurlCommand, CurlDialect)}：按方言分开做转义，产出确定性的
 *       curl.exe 单请求文本（超长按方言续行符折行）。</li>
 * </ul>
 *
 * <p><b>安全边界</b>：本类是纯函数实现——绝不执行命令、绝不展开变量与插值
 * （{@code $VAR}、{@code {{var}}} 原样保留，插值属上层）、绝不读取 {@code @file} 或
 * 标准输入（遇到即记阻断级损失 {@link #REASON_FILE_READ_REJECTED}，文件内容不进结果）。
 * {@code -u/--user} 的凭据整体替换为 {@link #PLACEHOLDER_BASIC_CREDENTIALS} 占位，
 * 密码不进结果任何字段。
 *
 * <p><b>flag 支持矩阵</b>：{@code -X/--request}；{@code -H/--header}（多条保留重复与顺序）；
 * {@code -d/--data/--data-raw/--data-ascii/--data-binary}（多条按出现顺序直接拼接并记
 * {@link #REASON_DATA_CONCATENATED}）；{@code -F/--form}（multipart 模型记
 * {@link #REASON_FILE_UPLOAD_UNSUPPORTED}）；{@code -G/--get}（data 按段并入 query）；
 * {@code -u/--user}（占位并记 {@link #REASON_BASIC_AUTH_REDACTED}）；{@code --url} 与裸 URL
 * （多个 URL 记 {@link #REASON_MULTI_URL_UNSUPPORTED}，仅保留最后一个）。
 * 无 {@code -X} 时按 curl 规则推断：有 -d 或 -F 为 POST，否则 GET。
 * 未知选项（长写法与短写法）记阻断级损失 {@link #REASON_UNKNOWN_OPTION} 且携带选项名。
 * 短 flag 支持附着取值（{@code -XPOST}），长选项支持 {@code --flag=value} 形态。
 *
 * <p><b>损失报告约定</b>：{@code objectId} 恒为 null（cURL 命令尚无对应 IR 对象）；
 * {@code pointer} 指向受影响的命令字段：{@code /url}、{@code /headers/Authorization}、
 * {@code /query}、{@code /body}、{@code /form}、{@code /form/<字段名>}，未知选项为 {@code /argv}。
 * 阻断项不中断解析：命令仍产出确定性结果，由调用方依据损失清单决定是否终止。
 *
 * <p><b>确定性</b>：同一 {@link CurlCommand} 在同一方言下多次 {@link #render} 输出逐字节一致；
 * render → parse 往返在 method/url/headers/query/body/formFields 上语义全等（可表达字段）。
 */
public final class CurlCodec {

    /** 格式标识，写入能力清单与损失报告。 */
    public static final String FORMAT_ID = "curl";

    /** -u/--user 凭据占位符：用户名保留在损失说明中，密码不写入任何字段。 */
    public static final String PLACEHOLDER_BASIC_CREDENTIALS = "secret:basic-credentials";

    /** 损失码：多条 -d/--data 按 curl 语义顺序直接拼接为单一请求体。 */
    public static final String REASON_DATA_CONCATENATED = "DATA_CONCATENATED";

    /** 损失码：multipart 表单（-F/--form）无法用单一请求体无损表达。 */
    public static final String REASON_FILE_UPLOAD_UNSUPPORTED = "FILE_UPLOAD_UNSUPPORTED";

    /** 损失码：@file / 标准输入引用被拒绝，绝不读取文件内容。 */
    public static final String REASON_FILE_READ_REJECTED = "FILE_READ_REJECTED";

    /** 损失码：未知选项（fallback 携带选项名），调用方决定终止或手工处理。 */
    public static final String REASON_UNKNOWN_OPTION = "UNKNOWN_OPTION";

    /** 损失码：一条命令携带多个 URL（等于重复执行多次请求），仅保留最后一个。 */
    public static final String REASON_MULTI_URL_UNSUPPORTED = "MULTI_URL_UNSUPPORTED";

    /** 损失码：-u/--user 凭据已替换为占位符。 */
    public static final String REASON_BASIC_AUTH_REDACTED = "BASIC_AUTH_REDACTED";

    /** 损失指针：请求体字段。 */
    public static final String POINTER_BODY = "/body";

    /** 损失指针：-G 并入的 query 参数。 */
    public static final String POINTER_QUERY = "/query";

    /** 损失指针：multipart 表单整体。 */
    public static final String POINTER_FORM = "/form";

    /** 损失指针：请求 URL。 */
    public static final String POINTER_URL = "/url";

    /** 损失指针：未知选项所在的 argv 位置。 */
    public static final String POINTER_ARGV = "/argv";

    /** 损失指针：-u/--user 映射出的认证头。 */
    public static final String POINTER_AUTHORIZATION = "/headers/Authorization";

    private static final String PROGRAM_NAME = "curl";

    private static final String PROGRAM_NAME_WITH_EXE = "curl.exe";

    private static final String METHOD_GET = "GET";

    private static final String METHOD_POST = "POST";

    private static final String HEADER_AUTHORIZATION = "Authorization";

    private static final String HEADER_AUTHORIZATION_BASIC_PREFIX = "Basic ";

    /** -d / -F 取值中的文件引用前缀（含标准输入 @-），一律拒绝读取。 */
    private static final String FILE_REFERENCE_PREFIX = "@";

    /** -G 模式下 data 段的分隔符（curl 语义：各段按 & 并入 URL query）。 */
    private static final String QUERY_SEPARATOR = "&";

    /** 单行渲染的长度上限，超出后按方言续行符折行。 */
    private static final int SINGLE_LINE_MAX_LENGTH = 120;

    private static final String POSIX_CONTINUATION = " \\\n";

    private static final String POWERSHELL_CONTINUATION = " `\n";

    private static final String CONTINUATION_INDENT = "  ";

    /** 两种方言下都无需引号保护的字符集（排除空格、引号、$、`、&、|、;、括号与 glob 字符等）。 */
    private static final String UNQUOTED_SAFE_CHARS =
            "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-/:@%+,^";

    /** method 的合法形态，见 {@link CurlCommand}。 */
    private static final Pattern METHOD_PATTERN = Pattern.compile("[A-Z]+");

    private CurlCodec() {
    }

    /**
     * 解析 cURL 命令文本为命令模型 + 损失清单。
     *
     * <p>两阶段：先按方言分词成 argv，再按 curl 语义解析 flags。未知选项、@file 引用、
     * multipart 表单等按损失清单如实上报（阻断项不中断），结构不可解析才抛出本异常。
     *
     * @param commandText 命令原文（单条命令，可含续行）
     * @param dialect     shell 方言（决定分词与转义规则）
     * @return 解析结果，永不返回 null
     * @throws CurlParseException 非 curl 命令、引号未闭合、缺少 URL、header 缺少冒号分隔等不可解析错误
     */
    public static CurlCommand parse(String commandText, CurlDialect dialect) {
        Objects.requireNonNull(commandText, "commandText must not be null");
        Objects.requireNonNull(dialect, "dialect must not be null");
        if (commandText.isBlank()) {
            throw new CurlParseException(commandText, 0, "命令文本为空白");
        }
        List<String> argv = ShellTokenizer.tokenize(commandText, dialect);
        if (argv.isEmpty() || !isCurlProgram(argv.get(0))) {
            throw new CurlParseException(commandText, 0, "命令必须以 " + PROGRAM_NAME + " / "
                    + PROGRAM_NAME_WITH_EXE + " 开头" + (argv.isEmpty() ? "" : "，实际首词为 " + argv.get(0)));
        }
        try {
            return parseArgv(commandText, argv);
        } catch (CurlParseException e) {
            throw e;
        } catch (IllegalArgumentException e) {
            // 记录模型（Header/NameValuePair/CurlCommand）的构造校验失败 → 归一为解析异常并附位置摘要
            throw new CurlParseException(commandText, -1, e.getMessage());
        }
    }

    /**
     * 渲染命令模型为确定性的 curl.exe 单请求文本。
     *
     * <p>转义按方言独立处理：POSIX 用单引号（内部 {@code '\''} 拼接），PowerShell 用
     * 双引号加反引号转义；method 为 GET 且无 body / 表单时省略 {@code -X}（由 curl 推断）；
     * 超过单行长度上限时按方言续行符折行。同一命令同一方言多次渲染逐字节一致。
     *
     * @param command 命令模型
     * @param dialect shell 方言
     * @return 可直接执行的命令文本
     */
    public static String render(CurlCommand command, CurlDialect dialect) {
        Objects.requireNonNull(command, "command must not be null");
        Objects.requireNonNull(dialect, "dialect must not be null");
        List<String> parts = new ArrayList<>();
        parts.add(dialect.programName());
        parts.add("--url");
        parts.add(escape(command.url(), dialect));
        if (!command.isPlainGet()) {
            parts.add("-X");
            parts.add(command.method());
        }
        for (Header header : command.headers()) {
            parts.add("-H");
            parts.add(escape(header.toFlagValue(), dialect));
        }
        for (NameValuePair field : command.formFields()) {
            parts.add("-F");
            parts.add(escape(field.toFlagValue(), dialect));
        }
        if (!command.query().isEmpty()) {
            parts.add("-G");
            for (NameValuePair pair : command.query()) {
                if (pair.value().indexOf('&') >= 0) {
                    throw new IllegalArgumentException("query 值不能包含 &（render → parse 无法往返）: " + pair.value());
                }
                parts.add("-d");
                parts.add(escape(pair.toFlagValue(), dialect));
            }
        } else if (command.body() != null) {
            parts.add("-d");
            parts.add(escape(command.body(), dialect));
        }
        return assemble(parts, dialect);
    }

    // ------------------------------------------------------------------
    // 解析：argv → flags → CurlCommand
    // ------------------------------------------------------------------

    private static CurlCommand parseArgv(String text, List<String> argv) {
        String methodRaw = null;
        String url = null;
        int urlCount = 0;
        boolean getFlag = false;
        boolean formUsed = false;
        List<Header> headers = new ArrayList<>();
        List<NameValuePair> formFields = new ArrayList<>();
        List<String> dataChunks = new ArrayList<>();
        List<ImportLoss> losses = new ArrayList<>();

        int i = 1;
        while (i < argv.size()) {
            String token = argv.get(i);
            if (token.startsWith("--")) {
                // 长选项：支持 --flag=value 形态
                int eq = token.indexOf('=');
                String name = eq > 0 ? token.substring(0, eq) : token;
                String attached = eq > 0 ? token.substring(eq + 1) : null;
                switch (name) {
                    case "--request" -> {
                        methodRaw = optionValue(argv, i, attached, name, text);
                        i = advance(i, attached);
                    }
                    case "--header" -> {
                        headers.add(parseHeader(optionValue(argv, i, attached, name, text), text));
                        i = advance(i, attached);
                    }
                    case "--data", "--data-raw", "--data-ascii", "--data-binary" -> {
                        dataChunks.add(optionValue(argv, i, attached, name, text));
                        i = advance(i, attached);
                    }
                    case "--form" -> {
                        formUsed = true;
                        addFormField(optionValue(argv, i, attached, name, text), formFields, losses);
                        i = advance(i, attached);
                    }
                    case "--user" -> {
                        addUser(optionValue(argv, i, attached, name, text), headers, losses);
                        i = advance(i, attached);
                    }
                    case "--url" -> {
                        url = optionValue(argv, i, attached, name, text);
                        urlCount++;
                        i = advance(i, attached);
                    }
                    case "--get" -> {
                        if (attached != null) {
                            losses.add(unknownOption(token));
                        } else {
                            getFlag = true;
                        }
                        i++;
                    }
                    default -> {
                        losses.add(unknownOption(name));
                        i++;
                    }
                }
            } else if (token.length() > 1 && token.charAt(0) == '-') {
                // 短选项：支持 -XPOST 附着取值形态
                char flag = token.charAt(1);
                String attached = token.length() > 2 ? token.substring(2) : null;
                switch (flag) {
                    case 'X' -> {
                        methodRaw = optionValue(argv, i, attached, "-X", text);
                        i = advance(i, attached);
                    }
                    case 'H' -> {
                        headers.add(parseHeader(optionValue(argv, i, attached, "-H", text), text));
                        i = advance(i, attached);
                    }
                    case 'd' -> {
                        dataChunks.add(optionValue(argv, i, attached, "-d", text));
                        i = advance(i, attached);
                    }
                    case 'F' -> {
                        formUsed = true;
                        addFormField(optionValue(argv, i, attached, "-F", text), formFields, losses);
                        i = advance(i, attached);
                    }
                    case 'u' -> {
                        addUser(optionValue(argv, i, attached, "-u", text), headers, losses);
                        i = advance(i, attached);
                    }
                    case 'G' -> {
                        if (attached != null) {
                            losses.add(unknownOption(token));
                        } else {
                            getFlag = true;
                        }
                        i++;
                    }
                    default -> {
                        losses.add(unknownOption(token));
                        i++;
                    }
                }
            } else {
                // 裸参数：URL（curl 允许多个 URL 等于重复执行，这里只保留最后一个并上报）
                url = token;
                urlCount++;
                i++;
            }
        }

        if (urlCount > 1) {
            losses.add(ImportLoss.blocked(null, POINTER_URL, REASON_MULTI_URL_UNSUPPORTED,
                    "一条 curl 命令携带多个 URL 等于重复执行多次请求；仅保留最后一个，复杂流程请拆分为多命令"));
        }
        if (url == null || url.isBlank()) {
            throw new CurlParseException(text, -1, "缺少请求 URL：应为第一个裸参数或 --url 的值");
        }

        // -G：data 按段并入 query；否则：data 按出现顺序直接拼接为 body（curl 语义）
        String body = null;
        List<NameValuePair> query = new ArrayList<>();
        if (getFlag) {
            for (String chunk : dataChunks) {
                if (chunk.startsWith(FILE_REFERENCE_PREFIX)) {
                    losses.add(fileReadRejected(POINTER_QUERY, chunk));
                }
                appendQueryPairs(chunk, query, text);
            }
        } else if (!dataChunks.isEmpty()) {
            for (String chunk : dataChunks) {
                if (chunk.startsWith(FILE_REFERENCE_PREFIX)) {
                    losses.add(fileReadRejected(POINTER_BODY, chunk));
                }
            }
            body = String.join("", dataChunks);
            if (dataChunks.size() > 1) {
                losses.add(ImportLoss.warning(null, POINTER_BODY, REASON_DATA_CONCATENATED,
                        "多次 -d/--data 按 curl 语义按出现顺序直接拼接（无分隔符），已合并为单一请求体"));
            }
        }

        // 方法推断：-X 优先；否则 -G → GET、有 -d/-F → POST、默认 GET
        String method;
        if (methodRaw != null) {
            method = normalizeMethod(methodRaw, text);
        } else if (getFlag) {
            method = METHOD_GET;
        } else if (!dataChunks.isEmpty() || formUsed) {
            method = METHOD_POST;
        } else {
            method = METHOD_GET;
        }

        return new CurlCommand(method, url, headers, query, body, formFields, losses);
    }

    /** 取选项值：附着形态（--flag=value / -Fvalue）直接用，否则消费下一个 argv。 */
    private static String optionValue(List<String> argv, int index, String attached, String flagText, String text) {
        if (attached != null) {
            return attached;
        }
        if (index + 1 >= argv.size()) {
            throw new CurlParseException(text, -1, "选项 " + flagText + " 缺少参数值");
        }
        return argv.get(index + 1);
    }

    /** 消费带值选项后的游标推进：附着形态前进 1，分离形态连同值一起前进 2。 */
    private static int advance(int index, String attached) {
        return index + (attached == null ? 2 : 1);
    }

    /** 解析 -H 取值：第一个冒号切分；无冒号时接受 curl 的 {@code "Name;"} 空值头形态。 */
    private static Header parseHeader(String raw, String text) {
        int colon = raw.indexOf(':');
        if (colon < 0) {
            if (raw.endsWith(";")) {
                return new Header(raw.substring(0, raw.length() - 1).trim(), "");
            }
            throw new CurlParseException(text, -1, "header 取值缺少 ':' 分隔（空值头请用 \"Name;\" 形态）: " + raw);
        }
        return new Header(raw.substring(0, colon).trim(), raw.substring(colon + 1).trim());
    }

    /** 解析 -F 取值：记 multipart 阻断损失；@file 引用再记文件读取拒绝，字段值原样保留。 */
    private static void addFormField(String raw, List<NameValuePair> formFields, List<ImportLoss> losses) {
        losses.add(ImportLoss.blocked(null, POINTER_FORM, REASON_FILE_UPLOAD_UNSUPPORTED,
                "multipart 表单（-F/--form）无法用单一请求体无损表达；字段按下述原样保留，"
                        + "复杂流程请拆分为多命令或改用其它格式导入"));
        int eq = raw.indexOf('=');
        String name = eq >= 0 ? raw.substring(0, eq) : raw;
        String value = eq >= 0 ? raw.substring(eq + 1) : "";
        if (value.startsWith(FILE_REFERENCE_PREFIX)) {
            losses.add(fileReadRejected(POINTER_FORM + "/" + name, value));
        }
        formFields.add(new NameValuePair(name, value));
    }

    /** 解析 -u 取值：凭据整体替换为占位符，用户名留在损失说明中，密码不写入任何字段。 */
    private static void addUser(String raw, List<Header> headers, List<ImportLoss> losses) {
        int colon = raw.indexOf(':');
        String username = colon >= 0 ? raw.substring(0, colon) : raw;
        headers.add(new Header(HEADER_AUTHORIZATION, HEADER_AUTHORIZATION_BASIC_PREFIX + PLACEHOLDER_BASIC_CREDENTIALS));
        losses.add(ImportLoss.warning(null, POINTER_AUTHORIZATION, REASON_BASIC_AUTH_REDACTED,
                "-u/--user 原始凭据已替换为占位符 " + PLACEHOLDER_BASIC_CREDENTIALS
                        + "（用户名 " + username + " 保留于本说明，密码不写入任何字段）"));
    }

    /** -G 模式：把一段 data 按 & 分段、每段按第一个 = 切成 query 参数。 */
    private static void appendQueryPairs(String chunk, List<NameValuePair> query, String text) {
        for (String segment : chunk.split(QUERY_SEPARATOR)) {
            if (segment.isEmpty()) {
                continue;
            }
            int eq = segment.indexOf('=');
            if (eq > 0) {
                query.add(new NameValuePair(segment.substring(0, eq), segment.substring(eq + 1)));
            } else if (eq == 0) {
                throw new CurlParseException(text, -1, "query 片段缺少名称: " + segment);
            } else {
                query.add(new NameValuePair(segment, ""));
            }
        }
    }

    private static String normalizeMethod(String raw, String text) {
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (!METHOD_PATTERN.matcher(upper).matches()) {
            throw new CurlParseException(text, -1, "无法识别的 HTTP 方法: " + raw);
        }
        return upper;
    }

    private static ImportLoss fileReadRejected(String pointer, String reference) {
        return ImportLoss.blocked(null, pointer, REASON_FILE_READ_REJECTED,
                "拒绝读取 " + reference + "：cURL 导入绝不自动读取文件或标准输入，请手工内联内容后再导入");
    }

    private static ImportLoss unknownOption(String optionName) {
        return ImportLoss.blocked(null, POINTER_ARGV, REASON_UNKNOWN_OPTION,
                "未知选项 " + optionName + "：P0 仅支持 -X/-H/-d/-F/-G/-u/--url 及其长写法，请处理后再导入");
    }

    private static boolean isCurlProgram(String token) {
        String name = token;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        return name.equalsIgnoreCase(PROGRAM_NAME) || name.equalsIgnoreCase(PROGRAM_NAME_WITH_EXE);
    }

    // ------------------------------------------------------------------
    // 渲染：按方言转义 + 确定性折行
    // ------------------------------------------------------------------

    private static String escape(String value, CurlDialect dialect) {
        return dialect == CurlDialect.POWERSHELL ? escapePowerShell(value) : escapePosix(value);
    }

    /** POSIX 转义：无需引号的保持原样，其余单引号包裹（内部单引号按 '\'' 关闭-转义-重开拼接）。 */
    private static String escapePosix(String value) {
        if (value.isEmpty()) {
            return "''";
        }
        if (isUnquotedSafe(value)) {
            return value;
        }
        return "'" + value.replace("'", "'\\''") + "'";
    }

    /** PowerShell 转义：无需引号的保持原样，其余双引号包裹并转义反引号、双引号与 $。 */
    private static String escapePowerShell(String value) {
        if (value.isEmpty()) {
            return "\"\"";
        }
        if (isUnquotedSafe(value)) {
            return value;
        }
        String escaped = value.replace("`", "``").replace("\"", "`\"").replace("$", "`$");
        return "\"" + escaped + "\"";
    }

    private static boolean isUnquotedSafe(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (UNQUOTED_SAFE_CHARS.indexOf(value.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }

    /** 单行不超上限时原样拼接，否则按方言续行符折行（每个参数独占一行，缩进两空格）。 */
    private static String assemble(List<String> parts, CurlDialect dialect) {
        String singleLine = String.join(" ", parts);
        if (singleLine.length() <= SINGLE_LINE_MAX_LENGTH) {
            return singleLine;
        }
        String continuation = dialect == CurlDialect.POWERSHELL ? POWERSHELL_CONTINUATION : POSIX_CONTINUATION;
        StringBuilder text = new StringBuilder(parts.get(0));
        for (int i = 1; i < parts.size(); i++) {
            text.append(continuation).append(CONTINUATION_INDENT).append(parts.get(i));
        }
        return text.toString();
    }
}
