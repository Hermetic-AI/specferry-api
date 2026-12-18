package io.specferry.adapters.git;

import java.time.Duration;
import java.util.List;

/**
 * Git 命令执行失败的运行时异常：携带命令数组摘要、退出码与 stderr 摘要（docs/00 ADR-006）。
 *
 * <p>异常消息与字段只包含命令参数数组、退出码、stderr 摘要和仓库目录——仓库路径本身允许出现在
 * 消息里；除此之外不携带任何敏感信息（凭据由操作系统管理，本适配器不接触，docs/01 §3）。
 *
 * <p>退出码语义：git 真实退出码为 0~255；负值是本类的哨兵值，分别表示超时、进程未启动、输出读取失败。
 */
public class GitCommandException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 哨兵退出码：命令超时，进程已被 destroy 终止（真实退出码不可得）。 */
    public static final int EXIT_CODE_TIMED_OUT = -1;

    /** 哨兵退出码：子进程未能启动（如系统未安装 git、工作目录不可见）。 */
    public static final int EXIT_CODE_LAUNCH_FAILED = -2;

    /** 哨兵退出码：进程已退出，但读取 stdout/stderr 管道失败。 */
    public static final int EXIT_CODE_READ_FAILED = -3;

    /** stderr 摘要的最大字符数，超出部分截断（异常消息不应无限膨胀）。 */
    static final int MAX_STDERR_SUMMARY_CHARS = 400;

    /** 摘要被截断时的结尾标记。 */
    private static final String TRUNCATED_SUFFIX = "…（截断）";

    /** 完整命令参数数组（含程序名 git），用于排障定位；不重排、不脱敏（参数本身不含凭据）。 */
    private final transient List<String> command;

    /** 退出码：git 真实退出码，或本类哨兵负值。 */
    private final int exitCode;

    /** stderr 摘要（截断后的原始文本，换行保留），可为空字符串。 */
    private final String stderrSummary;

    /**
     * 构造异常。
     *
     * @param message       人读消息（含命令摘要）
     * @param command       完整命令参数数组（含程序名 git）
     * @param exitCode      退出码（真实值或哨兵负值）
     * @param stderrSummary stderr 摘要，允许 {@code null}（按空串处理）
     */
    public GitCommandException(String message, List<String> command, int exitCode, String stderrSummary) {
        super(message);
        this.command = List.copyOf(command);
        this.exitCode = exitCode;
        this.stderrSummary = stderrSummary == null ? "" : stderrSummary;
    }

    /**
     * 命令超时：进程已被终止并抛出本异常。
     *
     * @param command 完整命令参数数组
     * @param timeout 配置的独立超时
     * @return 超时异常（退出码为 {@link #EXIT_CODE_TIMED_OUT}）
     */
    public static GitCommandException timedOut(List<String> command, Duration timeout) {
        return new GitCommandException(
                "Git 命令超时（独立超时 " + timeout.toMillis() + " ms），进程已终止: " + command,
                command, EXIT_CODE_TIMED_OUT, "");
    }

    /**
     * 命令以非零退出码失败：消息中包含 git 的原始 stderr 摘要（docs/01 §5「非快进 → 异常，message 含
     * git 原始 stderr 摘要」）。
     *
     * @param command  完整命令参数数组
     * @param exitCode git 退出码
     * @param stderr   git 原始 stderr（工厂内截断为摘要）
     * @return 失败异常
     */
    public static GitCommandException nonZeroExit(List<String> command, int exitCode, String stderr) {
        String summary = summarize(stderr);
        String stderrPart = summary.isEmpty() ? "<空>" : summary;
        return new GitCommandException(
                "Git 命令失败（exit=" + exitCode + "）: " + command + "；stderr: " + stderrPart,
                command, exitCode, summary);
    }

    /**
     * 子进程未能启动（git 未安装、工作目录不可见等）。
     *
     * @param command 完整命令参数数组
     * @param cause   启动失败的底层异常
     * @return 启动失败异常（退出码为 {@link #EXIT_CODE_LAUNCH_FAILED}）
     */
    public static GitCommandException launchFailed(List<String> command, Exception cause) {
        return new GitCommandException(
                "Git 命令无法启动: " + command + "；原因: " + cause,
                command, EXIT_CODE_LAUNCH_FAILED, cause.toString());
    }

    /**
     * 进程已退出，但读取 stdout/stderr 管道失败。
     *
     * @param command 完整命令参数数组
     * @param cause   读取失败的底层异常
     * @return 读取失败异常（退出码为 {@link #EXIT_CODE_READ_FAILED}）
     */
    public static GitCommandException readFailed(List<String> command, Exception cause) {
        return new GitCommandException(
                "Git 命令输出读取失败: " + command + "；原因: " + cause,
                command, EXIT_CODE_READ_FAILED, cause.toString());
    }

    /** 完整命令参数数组（不可变，含程序名 git）。 */
    public List<String> getCommand() {
        return command;
    }

    /** 退出码：git 真实退出码（0~255），或本类哨兵负值。 */
    public int getExitCode() {
        return exitCode;
    }

    /** stderr 摘要（截断后的原始文本），无输出时为空串。 */
    public String getStderrSummary() {
        return stderrSummary;
    }

    /** 归一化 stderr 并截断为摘要：去掉 CR、首尾空白，超过上限截断加标记。 */
    private static String summarize(String stderr) {
        if (stderr == null) {
            return "";
        }
        String normalized = stderr.replace("\r", "").strip();
        if (normalized.length() <= MAX_STDERR_SUMMARY_CHARS) {
            return normalized;
        }
        return normalized.substring(0, MAX_STDERR_SUMMARY_CHARS) + TRUNCATED_SUFFIX;
    }
}
