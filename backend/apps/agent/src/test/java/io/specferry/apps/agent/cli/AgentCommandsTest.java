package io.specferry.apps.agent.cli;

import io.specferry.adapters.file.IrFileStore;
import io.specferry.adapters.file.WorkspaceMeta;
import io.specferry.adapters.git.GitCli;
import io.specferry.apps.agent.SpecFerryAgent;
import io.specferry.apps.agent.config.AgentConfig;
import io.specferry.apps.agent.server.AgentServerClient;
import io.specferry.apps.agent.server.AgentServerException;
import io.specferry.apps.agent.sync.ConflictReport;
import io.specferry.apps.agent.sync.EngineFactory;
import io.specferry.apps.agent.sync.EngineOptions;
import io.specferry.apps.agent.sync.Outcome;
import io.specferry.apps.agent.sync.SyncEngine;
import io.specferry.apps.agent.sync.SyncReport;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.revision.ChangeOp;
import io.specferry.core.model.revision.ChangeResult;
import io.specferry.core.model.sync.SyncBinding;
import io.specferry.core.model.sync.SyncConflictRecord;
import io.specferry.core.model.sync.SyncPlan;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLI 命令与退出码映射测试（docs/03 §1.1）：fake SyncEngine + fake client，不经网络。
 *
 * <p>固定约定：version/help → 0；用法错误 → 1；sync 的 UP_TO_DATE/UPDATED → 0、CONFLICTS → 2
 * （逐条打印冲突对象）、ERROR 与引擎未实现 → 1、AgentServerException 的 AUTH/NETWORK → 3；
 * 未配置 server → 3 并带「先 login」提示（本实现选定并在类注释中写明）。
 */
class AgentCommandsTest {

    @TempDir
    Path tempDir;

    private static final String PASSWORD = "pw-123456";
    private static final String SERVER_URL = "http://127.0.0.1:8080";
    private static final String USERNAME = "alice";
    private static final String PROJECT_ID = UUID.randomUUID().toString();
    private static final String LINE_ID = UUID.randomUUID().toString();

    private final ByteArrayOutputStream stdoutBytes = new ByteArrayOutputStream();
    private final FakeClientFactory clientFactory = new FakeClientFactory();
    private final FakeEngine engine = new FakeEngine();

    private Path configFile;
    private AgentCommands commands;

    @BeforeEach
    void setUp() {
        configFile = tempDir.resolve("agent.json");
        commands = new AgentCommands(printWriter(), stdinOf(""), configFile, clientFactory, client -> engine);
    }

    // -------------------------------------------------------------------------
    // version / help（经主入口分发，覆盖 SpecFerryAgent.run 的映射）
    // -------------------------------------------------------------------------

    @Test
    void versionExitsZero() {
        int exit = agentRun("version");
        assertThat(exit).isZero();
        assertThat(stdout()).contains("SpecFerry Agent");
    }

    @Test
    void helpExitsZeroAndDocumentsExitCodes() {
        int exit = agentRun("help");
        assertThat(exit).isZero();
        assertThat(stdout()).contains("sync").contains("login").contains("退出码");
    }

    @Test
    void unknownCommandExitsOneWithHint() {
        int exit = agentRun("explode");
        assertThat(exit).isEqualTo(ExitCodes.ERROR);
        assertThat(stdout()).contains("未知命令");
    }

    @Test
    void usageErrorsExitOneWithHintAndUsage() {
        // 缺少必需选项
        assertThat(agentRun("bind", "--dir", tempDir.toString())).isEqualTo(ExitCodes.ERROR);
        assertThat(stdout()).contains("用法错误").contains("--project");
        resetOutput();
        // 目标目录不存在
        assertThat(agentRun("bind", "--dir", tempDir.resolve("absent").toString(),
                "--project", PROJECT_ID, "--line", LINE_ID)).isEqualTo(ExitCodes.ERROR);
        assertThat(stdout()).contains("--dir");
        resetOutput();
        // UUID 形态非法
        assertThat(agentRun("bind", "--dir", tempDir.toString(),
                "--project", "not-a-uuid", "--line", LINE_ID)).isEqualTo(ExitCodes.ERROR);
        assertThat(stdout()).contains("UUID v4");
        resetOutput();
        // 选项缺取值
        assertThat(agentRun("sync", "--dir", tempDir.toString(), "--project"))
                .isEqualTo(ExitCodes.ERROR);
        assertThat(stdout()).contains("缺少取值");
        assertThat(clientFactory.serverUrls).isEmpty();
    }

    // -------------------------------------------------------------------------
    // sync 退出码映射
    // -------------------------------------------------------------------------

    @Test
    void syncUpToDateAndUpdatedExitZero() {
        configure();
        engine.report = SyncReport.upToDate(5, List.of("无需变更"));
        assertThat(commands.sync(syncArgs())).isEqualTo(ExitCodes.OK);
        engine.report = new SyncReport(Outcome.UPDATED, 5, 5, "abc-head", List.of("已完成"), List.of());
        assertThat(commands.sync(syncArgs())).isEqualTo(ExitCodes.OK);
        assertThat(engine.lastOptions.dryRun()).isFalse();
        assertThat(stdout()).contains("无需变更").contains("同步完成");
    }

    @Test
    void syncDryRunUsesPreviewOptions() {
        configure();
        engine.report = SyncReport.upToDate(5, List.of());
        int exit = commands.sync(syncArgs("--dry-run"));
        assertThat(exit).isZero();
        assertThat(engine.lastOptions.dryRun()).isTrue();
    }

    @Test
    void syncConflictsExitTwoAndPrintEachObjectId() {
        configure();
        String objectId = UUID.randomUUID().toString();
        String secondObjectId = UUID.randomUUID().toString();
        engine.report = new SyncReport(Outcome.CONFLICTS, 5, -1, null,
                List.of("已完成合并预览"),
                List.of(new ConflictReport(objectId, "/paths/0", "本地与远端同时修改"),
                        new ConflictReport(secondObjectId, "", "双端同路径不同值")));
        int exit = commands.sync(syncArgs());
        assertThat(exit).isEqualTo(ExitCodes.CONFLICTS);
        assertThat(stdout()).contains(objectId).contains("/paths/0")
                .contains("本地与远端同时修改").contains(secondObjectId);
    }

    @Test
    void syncErrorExitOne() {
        configure();
        engine.report = new SyncReport(Outcome.ERROR, 5, -1, null, List.of("三方合并失败"), List.of());
        assertThat(commands.sync(syncArgs())).isEqualTo(ExitCodes.ERROR);
        assertThat(stdout()).contains("三方合并失败");
    }

    @Test
    void syncAuthOrNetworkFailureExitsThree() {
        configure();
        engine.failure = new AgentServerException(AgentServerException.Kind.AUTH, "登录已过期或未登录");
        assertThat(commands.sync(syncArgs())).isEqualTo(ExitCodes.AUTH_OR_NETWORK);
        engine.failure = new AgentServerException(AgentServerException.Kind.NETWORK, "无法连接服务端");
        assertThat(commands.sync(syncArgs())).isEqualTo(ExitCodes.AUTH_OR_NETWORK);
    }

    @Test
    void syncProtocolRejectionExitsOne() {
        configure();
        engine.failure = new AgentServerException(AgentServerException.Kind.PROTOCOL,
                "服务端拒绝了提交（HTTP 409，code=BASE_EXPIRED）：基线过期", "BASE_EXPIRED", 409);
        assertThat(commands.sync(syncArgs())).isEqualTo(ExitCodes.ERROR);
        assertThat(stdout()).contains("BASE_EXPIRED");
    }

    @Test
    void syncWithoutConfigExitsThreeWithLoginHint() {
        // 故意不写配置文件：授权前置条件不满足固定映射退出码 3（本实现的 CLI 落地约定，help 中写明）
        assertThat(commands.sync(syncArgs())).isEqualTo(ExitCodes.AUTH_OR_NETWORK);
        assertThat(stdout()).contains("尚未配置").contains("login");
        assertThat(clientFactory.serverUrls).isEmpty();
    }

    @Test
    void syncWithDefaultEngineReportsUnboundDirAsError() {
        configure();
        // RealSyncEngine 已由 EngineFactory 一行装配：未绑定目录按 ERROR 报告映射退出码 1
        AgentCommands defaultEngineCommands = new AgentCommands(printWriter(), stdinOf(""),
                configFile, clientFactory, EngineFactory::create);
        assertThat(defaultEngineCommands.sync(syncArgs())).isEqualTo(ExitCodes.ERROR);
        assertThat(stdout()).contains("未绑定");
    }

    // -------------------------------------------------------------------------
    // login
    // -------------------------------------------------------------------------

    @Test
    void loginWritesConfigWithoutEchoingPassword() {
        int exit = commands.login(args("login",
                "--server", SERVER_URL, "--username", USERNAME, "--password", PASSWORD));
        assertThat(exit).isZero();
        assertThat(clientFactory.serverUrls).containsExactly(SERVER_URL);
        assertThat(clientFactory.lastClient.lastLoginUsername).isEqualTo(USERNAME);
        assertThat(clientFactory.lastClient.lastLoginPassword).isEqualTo(PASSWORD);
        assertThat(stdout()).doesNotContain(PASSWORD);
        assertThat(AgentConfig.load(configFile)).hasValueSatisfying(stored -> {
            assertThat(stored.serverUrl()).isEqualTo(SERVER_URL);
            assertThat(stored.username()).isEqualTo(USERNAME);
        });
    }

    @Test
    void loginReadsPasswordFromStdinWhenNotGiven() {
        // 说明：若环境中已设置 SPECFERRY_AGENT_PASSWORD，密码会优先来自环境变量而非 stdin
        AgentCommands stdinCommands = new AgentCommands(printWriter(), stdinOf(PASSWORD + "\n"),
                configFile, clientFactory, client -> engine);
        int exit = stdinCommands.login(args("login", "--server", SERVER_URL, "--username", USERNAME));
        assertThat(exit).isZero();
        assertThat(clientFactory.lastClient.lastLoginPassword).isEqualTo(PASSWORD);
        assertThat(stdout()).doesNotContain(PASSWORD);
    }

    @Test
    void loginBadCredentialsExitsThreeAndKeepsConfigUntouched() {
        clientFactory.onLogin = new AgentServerException(AgentServerException.Kind.AUTH, "登录失败：用户名或密码错误");
        int exit = commands.login(args("login",
                "--server", SERVER_URL, "--username", USERNAME, "--password", PASSWORD));
        assertThat(exit).isEqualTo(ExitCodes.AUTH_OR_NETWORK);
        assertThat(configFile).doesNotExist();
        assertThat(stdout()).contains("登录失败");
    }

    // -------------------------------------------------------------------------
    // bind / status
    // -------------------------------------------------------------------------

    @Test
    void bindHappyPathWritesWorkspaceMetaAndInitsGit() throws IOException {
        configure();
        clientFactory.nextBinding = defaultBinding();
        Path dir = tempDir.resolve("workspace");
        Files.createDirectories(dir);
        int exit = commands.bind(args("bind", "--dir", dir.toString(),
                "--project", PROJECT_ID, "--line", LINE_ID, "--password", PASSWORD));
        assertThat(exit).isZero();
        assertThat(clientFactory.lastClient.lastBindProjectId).isEqualTo(PROJECT_ID);
        assertThat(clientFactory.lastClient.lastBindLineId).isEqualTo(LINE_ID);
        // 绑定游标已写盘：specferry.yaml + .specferry/local/workspace.json
        assertThat(new IrFileStore(dir).readWorkspaceMeta()).hasValueSatisfying(meta -> {
            assertThat(meta.projectId().value()).isEqualTo(PROJECT_ID);
            assertThat(meta.lineId().value()).isEqualTo(LINE_ID);
            assertThat(meta.ref()).isEqualTo("refs/heads/main");
        });
        // git init 已发生：.git 存在且缺省身份写入本地配置（可完成首次提交）
        assertThat(dir.resolve(".git")).exists();
        assertThat(stdout()).contains("绑定成功").contains("refs/heads/main");
    }

    @Test
    void bindServerRejectionExitsThreeForAuthFailure() {
        configure();
        clientFactory.onLogin = new AgentServerException(AgentServerException.Kind.AUTH, "登录失败：用户名或密码错误");
        int exit = commands.bind(args("bind", "--dir", tempDir.toString(),
                "--project", PROJECT_ID, "--line", LINE_ID, "--password", PASSWORD));
        assertThat(exit).isEqualTo(ExitCodes.AUTH_OR_NETWORK);
    }

    @Test
    void statusWithoutBindingExitsZeroWithHint() {
        assertThat(commands.status(args("status", "--dir", tempDir.toString()))).isZero();
        // 非 Git 仓库按未初始化展示，不视为失败
        assertThat(stdout()).contains("未绑定").contains("非 Git 仓库");
    }

    @Test
    void statusPrintsBindingAndGitState() throws IOException {
        configure();
        Path dir = tempDir.resolve("workspace");
        Files.createDirectories(dir);
        new IrFileStore(dir).writeWorkspaceMeta(new WorkspaceMeta(
                ObjectId.of(PROJECT_ID), ObjectId.of(LINE_ID), "refs/heads/main", ""));
        GitCli git = new GitCli(dir);
        git.init();
        git.ensureLocalIdentity();
        git.commitAll("init workspace");
        assertThat(commands.status(args("status", "--dir", dir.toString()))).isZero();
        String out = stdout();
        assertThat(out).contains(PROJECT_ID).contains(LINE_ID).contains("干净");
        assertThat(out).doesNotContain("尚无提交");
    }

    @Test
    void statusOnMissingDirectoryExitsOne() {
        assertThat(agentRun("status", "--dir", tempDir.resolve("absent").toString()))
                .isEqualTo(ExitCodes.ERROR);
        assertThat(stdout()).contains("--dir");
    }

    // -------------------------------------------------------------------------
    // 测试脚手架
    // -------------------------------------------------------------------------

    private int agentRun(String... args) {
        // 输出保留在 stdoutBytes 中供断言；多段断言的测试自行调用 resetOutput() 分隔
        return SpecFerryAgent.run(args, stdoutStream(), new ByteArrayInputStream(new byte[0]));
    }

    private PrintWriter printWriter() {
        return new PrintWriter(stdoutStream(), true);
    }

    private PrintStream stdoutStream() {
        return new PrintStream(stdoutBytes, true, StandardCharsets.UTF_8);
    }

    private BufferedReader stdinOf(String content) {
        return new BufferedReader(new java.io.StringReader(content));
    }

    private String stdout() {
        return stdoutBytes.toString(StandardCharsets.UTF_8);
    }

    private void resetOutput() {
        stdoutBytes.reset();
    }

    private void configure() {
        try {
            AgentConfig.save(configFile, SERVER_URL, USERNAME);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private CliArgs syncArgs(String... extra) {
        List<String> tokens = new java.util.ArrayList<>(List.of(
                "--dir", tempDir.toString(), "--password", PASSWORD));
        tokens.addAll(List.of(extra));
        return new CliArgs(tokens.toArray(String[]::new), AgentCommands.flagsOf("sync"));
    }

    private CliArgs args(String command, String... tokens) {
        return new CliArgs(tokens, AgentCommands.flagsOf(command));
    }

    private static SyncBinding defaultBinding() {
        return new SyncBinding(ObjectId.of(PROJECT_ID), ObjectId.of(LINE_ID), "refs/heads/main", "",
                0L, null, Sha256Digest.of(new byte[0]), 0L);
    }

    /** 记录型假客户端：登录可注入失败，绑定返回预设视图；其余调用不属于 CLI 映射范围。 */
    private static final class FakeClient implements AgentServerClient {

        private AgentServerException onLogin;
        String lastLoginUsername;
        String lastLoginPassword;
        String lastBindProjectId;
        String lastBindLineId;
        SyncBinding binding = defaultBinding();

        @Override
        public void login(String username, String password) {
            lastLoginUsername = username;
            lastLoginPassword = password;
            if (onLogin != null) {
                throw onLogin;
            }
        }

        @Override
        public SyncBinding bind(ObjectId projectId, ObjectId lineId, String ref, String subdir) {
            lastBindProjectId = projectId.value();
            lastBindLineId = lineId.value();
            return binding;
        }

        @Override
        public SyncPlan plan(ObjectId projectId, ObjectId lineId) {
            throw new UnsupportedOperationException("CLI 映射测试不涉及 plan");
        }

        @Override
        public ChangeResult apply(ObjectId projectId, ObjectId lineId, UUID runId, long baseRev,
                long expectedRev, String planToken, long generation, String localHead,
                List<ChangeOp> ops, List<SyncConflictRecord> conflicts) {
            throw new UnsupportedOperationException("CLI 映射测试不涉及 apply");
        }

        @Override
        public SyncBinding ack(UUID runId, String resultHead, long rev, Sha256Digest rootHash) {
            throw new UnsupportedOperationException("CLI 映射测试不涉及 ack");
        }

        @Override
        public void close() {
            // 无资源
        }
    }

    /** 假客户端工厂：记录 serverUrl，可注入登录失败与预设绑定。 */
    private static final class FakeClientFactory implements AgentCommands.ClientFactory {

        final List<String> serverUrls = new java.util.ArrayList<>();
        AgentServerException onLogin;
        SyncBinding nextBinding;
        FakeClient lastClient;

        @Override
        public AgentServerClient create(String serverUrl) {
            serverUrls.add(serverUrl);
            FakeClient client = new FakeClient();
            client.onLogin = onLogin;
            if (nextBinding != null) {
                client.binding = nextBinding;
            }
            lastClient = client;
            return client;
        }
    }

    /** 假引擎：返回预设报告或抛出预设异常，记录最近一次选项。 */
    private static final class FakeEngine implements SyncEngine {

        SyncReport report = SyncReport.upToDate(0, List.of());
        RuntimeException failure;
        EngineOptions lastOptions = EngineOptions.normal();

        @Override
        public SyncReport sync(Path workspaceDir, EngineOptions options) {
            lastOptions = options;
            if (failure != null) {
                throw failure;
            }
            return report;
        }
    }
}
