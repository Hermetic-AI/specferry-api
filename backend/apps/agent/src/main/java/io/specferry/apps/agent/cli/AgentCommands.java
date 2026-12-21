package io.specferry.apps.agent.cli;

import io.specferry.adapters.file.IrFileStore;
import io.specferry.adapters.file.WorkspaceMeta;
import io.specferry.adapters.git.GitCli;
import io.specferry.adapters.git.GitCommandException;
import io.specferry.apps.agent.config.AgentConfig;
import io.specferry.apps.agent.server.AgentServerClient;
import io.specferry.apps.agent.server.AgentServerException;
import io.specferry.apps.agent.server.OkHttpAgentServerClient;
import io.specferry.apps.agent.sync.ConflictReport;
import io.specferry.apps.agent.sync.EngineFactory;
import io.specferry.apps.agent.sync.EngineOptions;
import io.specferry.apps.agent.sync.SyncEngine;
import io.specferry.apps.agent.sync.SyncReport;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.sync.SyncBinding;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Agent 命令实现：login / bind / sync / status（docs/02 §1.1 Agent 形态、docs/03 §1.1 CLI）。
 *
 * <p>每个方法返回进程退出码（{@link ExitCodes}），由主入口 {@code System.exit} 收口；
 * 输出经注入的 {@link PrintWriter}（测试可捕获），密码经 {@code --password}、环境变量
 * {@code SPECFERRY_AGENT_PASSWORD} 或交互输入获得，不落盘、不回显。
 *
 * <p>需要服务端的命令（login/bind/sync）每次运行都重新登录建立会话——会话 Cookie 只存在于
 * 进程内存，不做凭据持久化（docs/04 §3：Agent 的刷新凭据存 OS 凭据库，P0 前先交互输入）。
 * 绑定后的 {@code bind} 走「服务端绑定 → 本地 git init（无仓库时）→ 写工作区绑定游标」顺序。
 */
public final class AgentCommands {

    /** 服务端客户端工厂：生产用 {@link OkHttpAgentServerClient}，测试可替换为假实现。 */
    public interface ClientFactory {

        /** 按服务端地址构造客户端。 */
        AgentServerClient create(String serverUrl);
    }

    /** 同步引擎工厂：生产用 {@link EngineFactory#create(AgentServerClient)}，测试注入假引擎。 */
    public interface EngineSupplier {

        /** 按客户端构造同步引擎。 */
        SyncEngine create(AgentServerClient client);
    }

    private static final String OPTION_SERVER = "server";
    private static final String OPTION_USERNAME = "username";
    private static final String OPTION_PASSWORD = "password";
    private static final String OPTION_DIR = "dir";
    private static final String OPTION_PROJECT = "project";
    private static final String OPTION_LINE = "line";
    private static final String OPTION_REF = "ref";
    private static final String OPTION_SUBDIR = "subdir";

    /** bind 未指定 ref 时的缺省 Git 引用（docs/01 §5 绑定的分支示例）。 */
    private static final String DEFAULT_REF = "refs/heads/main";

    /** Git 仓库内部目录名（bind 判断是否需要 git init 的标记）。 */
    private static final String GIT_DIR_NAME = ".git";

    /** 无开关选项集。 */
    private static final Set<String> NO_FLAGS = Set.of();

    private final PrintWriter out;
    private final BufferedReader stdin;
    private final Path configFile;
    private final ClientFactory clientFactory;
    private final EngineSupplier engineSupplier;

    /** 生产构造：默认配置文件、真实 OkHttp 客户端与引擎工厂。 */
    public AgentCommands(PrintWriter out, BufferedReader stdin) {
        this(out, stdin, AgentConfig.defaultConfigFile(), OkHttpAgentServerClient::new, EngineFactory::create);
    }

    /** 测试构造：注入配置文件路径、客户端工厂与引擎工厂。 */
    AgentCommands(PrintWriter out, BufferedReader stdin, Path configFile,
            ClientFactory clientFactory, EngineSupplier engineSupplier) {
        this.out = Objects.requireNonNull(out, "out must not be null");
        this.stdin = Objects.requireNonNull(stdin, "stdin must not be null");
        this.configFile = Objects.requireNonNull(configFile, "configFile must not be null");
        this.clientFactory = Objects.requireNonNull(clientFactory, "clientFactory must not be null");
        this.engineSupplier = Objects.requireNonNull(engineSupplier, "engineSupplier must not be null");
    }

    /** 参数令牌所属命令的开关集（sync 有 --dry-run，其余命令无开关）。 */
    public static Set<String> flagsOf(String command) {
        return "sync".equals(command) ? Set.of("dry-run") : NO_FLAGS;
    }

    /**
     * 登录：{@code login --server <url> --username <u> [--password <p>]}。
     * 成功后写配置（不含密码）并输出确认；授权或网络失败退出码 3。
     */
    public int login(CliArgs args) {
        String server = args.require(OPTION_SERVER);
        String username = args.require(OPTION_USERNAME);
        Optional<String> password = resolvePassword(args);
        if (password.isEmpty()) {
            return ExitCodes.AUTH_OR_NETWORK;
        }
        try (AgentServerClient client = clientFactory.create(server)) {
            client.login(username, password.get());
        } catch (AgentServerException e) {
            out.println("登录失败：" + e.getMessage());
            return ExitCodes.AUTH_OR_NETWORK;
        } catch (IllegalArgumentException e) {
            throw new CliUsageException(e.getMessage());
        }
        try {
            AgentConfig.save(configFile, server, username);
        } catch (IOException e) {
            out.println("登录成功，但写入配置失败：" + e.getMessage());
            return ExitCodes.ERROR;
        }
        out.println("登录成功：" + username + " @ " + server);
        out.println("配置已写入 " + configFile + "（仅保存 serverUrl 与 username，密码不落盘）");
        return ExitCodes.OK;
    }

    /**
     * 绑定：{@code bind --dir <dir> --project <uuid> --line <uuid> [--ref <ref>] [--subdir <s>]}。
     * 顺序：服务端绑定 → 无 .git 时本地 git init + 缺省身份 → 写工作区绑定游标 → 输出绑定信息。
     */
    public int bind(CliArgs args) {
        Path dir = requireDirectory(args);
        ObjectId projectId = requireObjectId(args, OPTION_PROJECT);
        ObjectId lineId = requireObjectId(args, OPTION_LINE);
        String ref = args.optional(OPTION_REF, DEFAULT_REF);
        String subdir = args.optional(OPTION_SUBDIR, null);
        Optional<AgentConfig.Stored> config = requireConfig();
        if (config.isEmpty()) {
            return ExitCodes.AUTH_OR_NETWORK;
        }
        Optional<String> password = resolvePassword(args);
        if (password.isEmpty()) {
            return ExitCodes.AUTH_OR_NETWORK;
        }
        try (AgentServerClient client = clientFactory.create(config.get().serverUrl())) {
            client.login(config.get().username(), password.get());
            SyncBinding binding = client.bind(projectId, lineId, ref, subdir);
            initGitIfNeeded(dir);
            new IrFileStore(dir).writeWorkspaceMeta(new WorkspaceMeta(projectId, lineId, ref, subdir));
            printBinding(dir, binding);
            return ExitCodes.OK;
        } catch (AgentServerException e) {
            out.println("绑定失败：" + e.getMessage());
            return e.kind() == AgentServerException.Kind.PROTOCOL ? ExitCodes.ERROR : ExitCodes.AUTH_OR_NETWORK;
        } catch (GitCommandException e) {
            out.println("Git 初始化失败：" + e.getMessage());
            return ExitCodes.ERROR;
        } catch (IOException e) {
            out.println("写工作区元数据失败：" + e.getMessage());
            return ExitCodes.ERROR;
        } catch (IllegalArgumentException e) {
            throw new CliUsageException(e.getMessage());
        }
    }

    /**
     * 同步：{@code sync --dir <dir> [--dry-run]}。
     * 按报告映射退出码：UP_TO_DATE/UPDATED → 0，CONFLICTS → 2（逐条打印），ERROR → 1，
     * {@link AgentServerException} 的 AUTH/NETWORK → 3（PROTOCOL → 1）。
     */
    public int sync(CliArgs args) {
        Path dir = requireDirectory(args);
        boolean dryRun = args.flag("dry-run");
        Optional<AgentConfig.Stored> config = requireConfig();
        if (config.isEmpty()) {
            return ExitCodes.AUTH_OR_NETWORK;
        }
        Optional<String> password = resolvePassword(args);
        if (password.isEmpty()) {
            return ExitCodes.AUTH_OR_NETWORK;
        }
        try (AgentServerClient client = clientFactory.create(config.get().serverUrl())) {
            client.login(config.get().username(), password.get());
            SyncEngine engine = engineSupplier.create(client);
            EngineOptions options = dryRun ? EngineOptions.preview() : EngineOptions.normal();
            SyncReport report = engine.sync(dir, options);
            return reportExitCode(report);
        } catch (AgentServerException e) {
            out.println("同步失败：" + e.getMessage());
            return e.kind() == AgentServerException.Kind.PROTOCOL ? ExitCodes.ERROR : ExitCodes.AUTH_OR_NETWORK;
        } catch (RuntimeException e) {
            // 引擎未实现（UnsupportedOperationException）与引擎内部失败统一按执行失败处理
            out.println("同步失败：" + e.getMessage());
            return ExitCodes.ERROR;
        }
    }

    /**
     * 状态：{@code status --dir <dir>}。读工作区绑定游标与 Git 状态，不联网。
     */
    public int status(CliArgs args) {
        Path dir = requireDirectory(args);
        try {
            printWorkspaceMeta(dir);
        } catch (IOException e) {
            out.println("读取工作区元数据失败：" + e.getMessage());
            return ExitCodes.ERROR;
        }
        try {
            printGitStatus(dir);
        } catch (GitCommandException e) {
            out.println("Git 状态读取失败：" + e.getMessage());
            return ExitCodes.ERROR;
        }
        return ExitCodes.OK;
    }

    // -------------------------------------------------------------------------
    // 各命令的内部步骤
    // -------------------------------------------------------------------------

    private void printBinding(Path dir, SyncBinding binding) {
        out.println("绑定成功：" + dir);
        out.println("  项目: " + binding.projectId().value());
        out.println("  协作线: " + binding.lineId().value());
        out.println("  ref: " + binding.ref());
        out.println("  子目录: " + (binding.subdir().isEmpty() ? "（整个仓库）" : binding.subdir()));
        out.println("  基线: rev=" + binding.baseRev() + headSuffix(binding.baseHead()));
        out.println("  代次: " + binding.generation());
        if (binding.id() != null) {
            out.println("  绑定 ID: " + binding.id().value());
        }
    }

    private String headSuffix(String baseHead) {
        return baseHead == null ? "" : " head=" + baseHead;
    }

    /** 目录尚不是 Git 仓库时初始化并补缺省提交者身份（docs/01 §3「Git 目录约定」）。 */
    private void initGitIfNeeded(Path dir) {
        if (Files.exists(dir.resolve(GIT_DIR_NAME))) {
            return;
        }
        GitCli git = new GitCli(dir);
        git.init();
        git.ensureLocalIdentity();
    }

    private int reportExitCode(SyncReport report) {
        for (String message : report.messages()) {
            out.println(message);
        }
        return switch (report.outcome()) {
            case UP_TO_DATE -> {
                out.println("结论：本地与远端一致，无需变更" + revSummary(report));
                yield ExitCodes.OK;
            }
            case UPDATED -> {
                out.println("结论：同步完成" + revSummary(report));
                yield ExitCodes.OK;
            }
            case CONFLICTS -> {
                out.println("结论：存在待人工解决的冲突，未向服务端提交任何变更（退出码 2）" + revSummary(report));
                for (ConflictReport conflict : report.conflicts()) {
                    out.println("  冲突对象 " + conflict.objectId() + " @ " + conflict.pointer()
                            + "：" + conflict.hint());
                }
                yield ExitCodes.CONFLICTS;
            }
            case ERROR -> {
                out.println("结论：同步失败（退出码 1），原因见上方说明");
                yield ExitCodes.ERROR;
            }
        };
    }

    private String revSummary(SyncReport report) {
        StringBuilder summary = new StringBuilder("（远端水位 rev=").append(report.remoteRev());
        // appliedRev 为负表示未提交（SyncReport 的 NOT_APPLIED 哨兵）
        if (report.appliedRev() >= 0) {
            summary.append("，生效 revision ").append(report.appliedRev());
        }
        if (report.localHead() != null) {
            summary.append("，本地 HEAD ").append(report.localHead());
        }
        return summary.append("）").toString();
    }

    private void printWorkspaceMeta(Path dir) throws IOException {
        IrFileStore store = new IrFileStore(dir);
        Optional<WorkspaceMeta> meta = store.readWorkspaceMeta();
        if (meta.isEmpty()) {
            out.println("未绑定：目录 " + dir + " 缺少工作区绑定游标（.specferry/local/workspace.json），请先执行 bind");
            return;
        }
        WorkspaceMeta workspace = meta.get();
        out.println("绑定信息：" + dir);
        out.println("  项目: " + workspace.projectId().value());
        if (workspace.lineId() != null) {
            out.println("  协作线: " + workspace.lineId().value());
        }
        if (workspace.ref() != null) {
            out.println("  ref: " + workspace.ref());
        }
        if (workspace.subdir() != null && !workspace.subdir().isEmpty()) {
            out.println("  子目录: " + workspace.subdir());
        }
    }

    /** 目录不是 Git 仓库时按未初始化展示（status 只读、不联网，不视为失败）；其余读取 HEAD 与工作树状态。 */
    private void printGitStatus(Path dir) {
        GitCli git = new GitCli(dir);
        try {
            out.println("  HEAD: " + git.head().orElse("（尚无提交）"));
            out.println("  工作树: " + (git.isClean() ? "干净" : "存在未提交变更"));
        } catch (GitCommandException e) {
            // rev-parse 在非仓库目录以非零码失败：按未初始化 Git 展示，不放大为命令失败
            out.println("  Git:（非 Git 仓库）");
        }
    }

    // -------------------------------------------------------------------------
    // 参数与凭据解析
    // -------------------------------------------------------------------------

    private Path requireDirectory(CliArgs args) {
        Path dir = Path.of(args.require(OPTION_DIR));
        if (!Files.isDirectory(dir)) {
            throw new CliUsageException("--dir 必须是已存在的目录: " + dir);
        }
        return dir.toAbsolutePath().normalize();
    }

    private ObjectId requireObjectId(CliArgs args, String name) {
        String text = args.require(name);
        try {
            return ObjectId.of(text);
        } catch (IllegalArgumentException e) {
            throw new CliUsageException("--" + name + " 必须是小写规范形式的 UUID v4: " + text);
        }
    }

    /** 未配置服务器/账号时的统一提示（映射退出码 3：授权前置条件不满足）。 */
    private Optional<AgentConfig.Stored> requireConfig() {
        Optional<AgentConfig.Stored> stored = AgentConfig.load(configFile);
        if (stored.isEmpty()) {
            out.println("尚未配置服务器与账号（缺少 " + configFile + "），请先执行："
                    + "specferry-agent login --server <url> --username <用户名>");
        }
        return stored;
    }

    /**
     * 密码解析顺序：{@code --password} → 环境变量 {@code SPECFERRY_AGENT_PASSWORD} → 交互输入。
     * 密码不回显、不落盘；无法获得时返回空（命令映射退出码 3）。
     */
    private Optional<String> resolvePassword(CliArgs args) {
        String fromArgs = args.optional(OPTION_PASSWORD, null);
        if (fromArgs != null) {
            return Optional.of(fromArgs);
        }
        String fromEnv = System.getenv(AgentConfig.ENV_PASSWORD);
        if (fromEnv != null && !fromEnv.isBlank()) {
            return Optional.of(fromEnv);
        }
        Console console = System.console();
        if (console != null) {
            return Optional.of(new String(console.readPassword("请输入密码：")));
        }
        try {
            String line = stdin.readLine();
            if (line == null) {
                out.println("无法获得密码：标准输入已关闭。请用 --password、环境变量 "
                        + AgentConfig.ENV_PASSWORD + " 或在交互终端中输入");
                return Optional.empty();
            }
            return Optional.of(line.strip());
        } catch (IOException e) {
            out.println("读取密码失败：" + e.getMessage());
            return Optional.empty();
        }
    }
}
