package io.specferry.apps.agent;

import io.specferry.apps.agent.cli.AgentCommands;
import io.specferry.apps.agent.cli.CliArgs;
import io.specferry.apps.agent.cli.CliUsageException;
import io.specferry.apps.agent.cli.ExitCodes;
import io.specferry.contract.Product;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;

/**
 * SpecFerry 本机 Agent 命令行入口（docs/02 §1.1、docs/03 §1.1）。
 *
 * <p>命令：{@code version / help / login / bind / sync / status}；参数解析手写（不引 CLI 库）。
 * 退出码契约见 {@link ExitCodes}：0 成功、1 执行失败或用法错误、2 冲突待审阅、3 授权或网络失败
 * （含未配置）。密码经 {@code --password}、环境变量 {@code SPECFERRY_AGENT_PASSWORD} 或交互输入；
 * {@code System.console()} 可用时以 {@code readPassword} 免回显读取，否则从标准输入读一行。
 */
public final class SpecFerryAgent {

    /** 版本信息取不到（如裸 classpath 运行）时的回退值。 */
    private static final String FALLBACK_VERSION = "dev";

    private static final String COMMAND_VERSION = "version";
    private static final String COMMAND_HELP = "help";
    private static final String COMMAND_LOGIN = "login";
    private static final String COMMAND_BIND = "bind";
    private static final String COMMAND_SYNC = "sync";
    private static final String COMMAND_STATUS = "status";

    private static final Set<String> COMMANDS =
            Set.of(COMMAND_VERSION, COMMAND_HELP, COMMAND_LOGIN, COMMAND_BIND, COMMAND_SYNC, COMMAND_STATUS);

    private SpecFerryAgent() {
    }

    /**
     * 进程入口：把 {@link #run} 的返回值作为进程退出码。
     *
     * @param args 命令行参数
     */
    public static void main(String[] args) {
        System.exit(run(args, System.out, System.in));
    }

    /**
     * 执行一次命令并返回退出码（测试与内嵌调用入口，不调用 System.exit）。
     *
     * @param args   命令行参数
     * @param stdout 标准输出
     * @param stdin  标准输入（密码回退读取源）
     * @return 进程退出码（docs/03 §1.1）
     */
    public static int run(String[] args, PrintStream stdout, InputStream stdin) {
        PrintWriter out = new PrintWriter(stdout, true);
        BufferedReader in = new BufferedReader(new InputStreamReader(stdin, StandardCharsets.UTF_8));
        if (args.length == 0) {
            printHelp(out);
            return ExitCodes.OK;
        }
        String command = args[0];
        if (!COMMANDS.contains(command)) {
            out.println("未知命令：" + command);
            printHelp(out);
            return ExitCodes.ERROR;
        }
        if (COMMAND_VERSION.equals(command)) {
            out.println(versionText());
            return ExitCodes.OK;
        }
        if (COMMAND_HELP.equals(command) || "--help".equals(command) || "-h".equals(command)) {
            printHelp(out);
            return ExitCodes.OK;
        }
        try {
            return dispatch(command, rest(args), out, in);
        } catch (CliUsageException e) {
            out.println("用法错误：" + e.getMessage());
            out.println(usageOf(command));
            return ExitCodes.ERROR;
        } catch (RuntimeException e) {
            out.println("执行失败：" + e.getMessage());
            return ExitCodes.ERROR;
        }
    }

    private static int dispatch(String command, String[] tokens, PrintWriter out, BufferedReader in) {
        CliArgs args = new CliArgs(tokens, AgentCommands.flagsOf(command));
        AgentCommands commands = new AgentCommands(out, in);
        return switch (command) {
            case COMMAND_LOGIN -> commands.login(args);
            case COMMAND_BIND -> commands.bind(args);
            case COMMAND_SYNC -> commands.sync(args);
            case COMMAND_STATUS -> commands.status(args);
            default -> throw new CliUsageException("不支持的命令: " + command);
        };
    }

    private static String[] rest(String[] args) {
        return args.length <= 1 ? new String[0] : Arrays.copyOfRange(args, 1, args.length);
    }

    private static void printHelp(PrintWriter out) {
        out.println(HELP_TEXT.formatted(versionText()));
    }

    private static String usageOf(String command) {
        return switch (command) {
            case COMMAND_LOGIN -> USAGE_LOGIN;
            case COMMAND_BIND -> USAGE_BIND;
            case COMMAND_SYNC -> USAGE_SYNC;
            case COMMAND_STATUS -> USAGE_STATUS;
            default -> USAGE_TOP.formatted(versionText());
        };
    }

    private static String versionText() {
        Package pkg = SpecFerryAgent.class.getPackage();
        String version = pkg == null ? null : pkg.getImplementationVersion();
        return Product.NAME + " Agent " + (version == null ? FALLBACK_VERSION : version)
                + "（" + Product.NAME_ZH + " 本机 Agent，API " + Product.API_VERSION + "）";
    }

    private static final String USAGE_TOP = "用法：specferry-agent <命令> [选项]（版本：%s）";

    private static final String USAGE_LOGIN =
            "用法：login --server <url> --username <用户名> [--password <密码>]";

    private static final String USAGE_BIND =
            "用法：bind --dir <目录> --project <项目UUID> --line <协作线UUID> [--ref <引用>] [--subdir <子目录>]";

    private static final String USAGE_SYNC = "用法：sync --dir <目录> [--dry-run]";

    private static final String USAGE_STATUS = "用法：status --dir <目录>";

    private static final String HELP_TEXT = """
            SpecFerry 本机 Agent（%s）

            用法：specferry-agent <命令> [选项]

            命令：
              version                                  显示版本
              help                                     显示本帮助
              login  --server <url> --username <用户名> [--password <密码>]
                                                       登录服务端并保存配置（密码不落盘）
              bind   --dir <目录> --project <UUID> --line <UUID> [--ref <引用>] [--subdir <子目录>]
                                                       绑定本地目录与平台协作线
              sync   --dir <目录> [--dry-run]           执行一次同步（--dry-run 只预览，不提交）
              status --dir <目录>                       查看绑定与 Git 状态（不联网）

            密码来源：--password、环境变量 SPECFERRY_AGENT_PASSWORD 或交互输入；密码永不落盘。

            退出码：
              0  成功（含同步 UP_TO_DATE / UPDATED）
              1  执行失败或用法错误（含协议类拒绝 404/409/422）
              2  存在待人工解决的同步冲突（CONFLICTS）
              3  授权或网络失败（未配置/未登录、凭据无效、限速、会话过期、网络错误）
            """;
}
