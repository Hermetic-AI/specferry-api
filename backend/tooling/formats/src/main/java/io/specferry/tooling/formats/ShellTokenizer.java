package io.specferry.tooling.formats;

import java.util.ArrayList;
import java.util.List;

/**
 * shell 方言分词器（docs/03 §3.1：按 shell 方言独立分词，先分词成 argv 再按 curl 语义解析 flags）。
 *
 * <p>两阶段中的第一阶段：把命令文本按方言规则切成 argv 词元列表。只做词法，不做任何
 * 变量展开 / 插值 / 执行——{@code $VAR} 与 {@code {{var}}} 原样保留在词元内（插值属上层）。
 *
 * <p><b>POSIX 规则</b>：单引号内全部字面（内部不允许再出现单引号，惯例用 {@code '\''}
 * 关闭-转义-重开拼接）；双引号内反斜杠仅在 {@code " \ $ `} 与换行前生效，其余保持字面，
 * 因此 {@code \n} 的两字符序列在 --data 里原样传递；引号外的反斜杠转义下一个字符；
 * 行尾反斜杠续行（删除反斜杠与换行，前后词元直接相接）。
 *
 * <p><b>PowerShell 规则</b>：单引号内字面，内部 {@code ''} 转义为单引号；双引号内用反引号
 * 转义（{@code `"}、`` `` ``、{@code `$}、{@code `n}/{@code `r}/{@code `t} 等），
 * {@code $} 不展开（插值属上层）；行尾反引号续行。
 *
 * <p>引号 / 反引号未闭合抛 {@link CurlParseException} 并携带位置摘要。空引号词元
 * （{@code ''} / {@code ""}）产出空字符串词元。
 */
final class ShellTokenizer {

    private ShellTokenizer() {
    }

    /**
     * 按方言把命令文本分词为 argv。
     *
     * @param text    命令原文
     * @param dialect shell 方言
     * @return argv 词元列表（含命令程序名本身）
     * @throws CurlParseException 引号未闭合、行尾转义缺少字符等词法错误
     */
    static List<String> tokenize(String text, CurlDialect dialect) {
        return dialect == CurlDialect.POWERSHELL ? tokenizePowerShell(text) : tokenizePosix(text);
    }

    // ------------------------------------------------------------------
    // POSIX
    // ------------------------------------------------------------------

    private static List<String> tokenizePosix(String text) {
        List<String> argv = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        boolean hasWord = false;
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '\'') {
                // 单引号：内部无条件字面
                int close = text.indexOf('\'', i + 1);
                if (close < 0) {
                    throw new CurlParseException(text, i, "未闭合的单引号");
                }
                word.append(text, i + 1, close);
                hasWord = true;
                i = close + 1;
            } else if (c == '"') {
                i = readPosixDoubleQuoted(text, i, word);
                hasWord = true;
            } else if (c == '\\') {
                int afterContinuation = continuationEnd(text, i + 1);
                if (afterContinuation >= 0) {
                    // 行尾反斜杠续行：删除反斜杠与换行
                    i = afterContinuation;
                } else if (i + 1 >= text.length()) {
                    throw new CurlParseException(text, i, "反斜杠转义缺少被转义字符");
                } else {
                    // 引号外反斜杠转义下一个任意字符
                    word.append(text.charAt(i + 1));
                    hasWord = true;
                    i += 2;
                }
            } else if (isWhitespace(c)) {
                if (hasWord) {
                    argv.add(word.toString());
                    word.setLength(0);
                    hasWord = false;
                }
                i++;
            } else {
                word.append(c);
                hasWord = true;
                i++;
            }
        }
        if (hasWord) {
            argv.add(word.toString());
        }
        return argv;
    }

    /** 读取 POSIX 双引号词元（start 指向开引号），返回结束后的下标。 */
    private static int readPosixDoubleQuoted(String text, int start, StringBuilder word) {
        int i = start + 1;
        while (true) {
            if (i >= text.length()) {
                throw new CurlParseException(text, start, "未闭合的双引号");
            }
            char c = text.charAt(i);
            if (c == '"') {
                return i + 1;
            }
            if (c == '\\' && i + 1 < text.length()) {
                int afterContinuation = continuationEnd(text, i + 1);
                if (afterContinuation >= 0) {
                    // 双引号内的行尾反斜杠续行：删除反斜杠与换行
                    i = afterContinuation;
                    continue;
                }
                char next = text.charAt(i + 1);
                if (next == '"' || next == '\\' || next == '$' || next == '`') {
                    word.append(next);
                } else {
                    // 其余保持字面：\n 在 --data 里按两字符原样传递（docs/03 §3.1）
                    word.append(c).append(next);
                }
                i += 2;
                continue;
            }
            word.append(c);
            i++;
        }
    }

    // ------------------------------------------------------------------
    // PowerShell
    // ------------------------------------------------------------------

    private static List<String> tokenizePowerShell(String text) {
        List<String> argv = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        boolean hasWord = false;
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '\'') {
                i = readPowerShellSingleQuoted(text, i, word);
                hasWord = true;
            } else if (c == '"') {
                i = readPowerShellDoubleQuoted(text, i, word);
                hasWord = true;
            } else if (c == '`') {
                int afterContinuation = continuationEnd(text, i + 1);
                if (afterContinuation >= 0) {
                    // 行尾反引号续行：删除反引号与换行
                    i = afterContinuation;
                } else if (i + 1 >= text.length()) {
                    throw new CurlParseException(text, i, "反引号转义缺少被转义字符");
                } else {
                    word.append(text.charAt(i + 1));
                    hasWord = true;
                    i += 2;
                }
            } else if (isWhitespace(c)) {
                if (hasWord) {
                    argv.add(word.toString());
                    word.setLength(0);
                    hasWord = false;
                }
                i++;
            } else {
                word.append(c);
                hasWord = true;
                i++;
            }
        }
        if (hasWord) {
            argv.add(word.toString());
        }
        return argv;
    }

    /** 读取 PowerShell 单引号词元：内部全部字面，'' 转义为单引号。 */
    private static int readPowerShellSingleQuoted(String text, int start, StringBuilder word) {
        int i = start + 1;
        while (true) {
            if (i >= text.length()) {
                throw new CurlParseException(text, start, "未闭合的单引号");
            }
            char c = text.charAt(i);
            if (c == '\'') {
                if (i + 1 < text.length() && text.charAt(i + 1) == '\'') {
                    word.append('\'');
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            word.append(c);
            i++;
        }
    }

    /** 读取 PowerShell 双引号词元：反引号转义，$ 不展开（插值属上层）。 */
    private static int readPowerShellDoubleQuoted(String text, int start, StringBuilder word) {
        int i = start + 1;
        while (true) {
            if (i >= text.length()) {
                throw new CurlParseException(text, start, "未闭合的双引号");
            }
            char c = text.charAt(i);
            if (c == '"') {
                return i + 1;
            }
            if (c == '`' && i + 1 < text.length()) {
                int afterContinuation = continuationEnd(text, i + 1);
                if (afterContinuation >= 0) {
                    // 双引号内的行尾反引号续行：删除反引号与换行
                    i = afterContinuation;
                    continue;
                }
                char next = text.charAt(i + 1);
                switch (next) {
                    case 'n' -> word.append('\n');
                    case 'r' -> word.append('\r');
                    case 't' -> word.append('\t');
                    default -> word.append(next);
                }
                i += 2;
                continue;
            }
            word.append(c);
            i++;
        }
    }

    // ------------------------------------------------------------------
    // 公共词法
    // ------------------------------------------------------------------

    /** 转义符（反斜杠 / 反引号）之后是否构成续行（LF 或 CRLF），是则返回续行之后的下标，否则 -1。 */
    private static int continuationEnd(String text, int newlineIndex) {
        if (newlineIndex >= text.length()) {
            return -1;
        }
        char c = text.charAt(newlineIndex);
        if (c == '\n') {
            return newlineIndex + 1;
        }
        if (c == '\r') {
            return newlineIndex + 1 < text.length() && text.charAt(newlineIndex + 1) == '\n'
                    ? newlineIndex + 2
                    : newlineIndex + 1;
        }
        return -1;
    }

    /** 词元分隔空白：空格、制表符与各类换行。 */
    private static boolean isWhitespace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f';
    }
}
