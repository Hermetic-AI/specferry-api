package io.specferry.apps.agent.cli;

/**
 * 命令行用法错误：缺少必需选项、取值非法、无法识别的参数等。
 *
 * <p>不携带退出码——统一由主入口映射为 {@code ExitCodes.ERROR}（1）并打印用法提示。
 */
public class CliUsageException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * 构造用法错误。
     *
     * @param message 面向人的说明
     */
    public CliUsageException(String message) {
        super(message);
    }
}
