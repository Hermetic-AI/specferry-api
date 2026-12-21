package io.specferry.adapters.git;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 系统 Git CLI 适配器（docs/00 ADR-006「受控参数的系统 Git CLI」、docs/01 §3「Git 目录约定」）。
 *
 * <p>以 {@link ProcessBuilder} 参数数组调用系统 git：每条命令在独立工作目录（仓库根）下执行、
 * 各自带独立超时，超时即终止进程并抛 {@link GitCommandException}。本类只覆盖本地命令
 * （status / rev-parse / add / commit / merge --ff-only / worktree，外加首次绑定用的
 * init 与 config --local），P0 不含 pull / fetch / push
 * 等网络命令，也不做凭据管理——凭据复用操作系统凭据管理器（docs/00 ADR-006）。
 *
 * <p>职责边界（docs/01 §3）：仓库路径由调用方确认为用户确认的可信目录；未知来源仓库应由调用方
 * 先仅以数据方式打开，不得交给本类做写操作。同步协议中的时序与互斥（检查 H、干净状态、
 * merge --ff-only、本地互斥锁）由上层负责，本类只提供单条命令的受控执行。
 *
 * <h2>安全约束逐条落实（docs/01 §3）</h2>
 *
 * <ul>
 *   <li><b>参数数组、禁 shell 拼接</b>：{@link #execute} 用 {@link ProcessBuilder} 直接传 argv，
 *       提交信息、ref、路径都是独立参数元素，无任何 shell 解释（即使内容含空格/引号/连字符）。</li>
 *   <li><b>仓库路径由调用方确认为可信目录</b>：构造器校验仓库目录存在且为目录
 *       （{@link #GitCli(Path, Duration)}）；调用方对目录可信性负责。</li>
 *   <li><b>禁用自动 hooks</b>：{@link #commitAll} 的 commit 追加 {@code --no-verify}。</li>
 *   <li><b>禁递归子模块更新</b>：命令白名单不含 submodule；{@code add -A} / {@code worktree add}
 *       都不触发子模块递归更新。</li>
 *   <li><b>禁外部 diff、不受信任过滤器</b>：本类不暴露任何 diff / textconv 命令（未来若加 diff
 *       必须携带 {@code --no-ext-diff}）；worktree 检出会触发 smudge/clean 过滤器，
 *       以「仓库可信」为前提，未知来源仓库不进本类。</li>
 *   <li><b>不执行 pull / fetch / push</b>：公开方法即命令白名单，无网络命令；
 *       网络操作由调用方单独显式控制（P0 不含）。</li>
 *   <li><b>每条命令独立超时</b>：默认 30 秒（{@link #DEFAULT_TIMEOUT}），构造器可配；
 *       超时/中断时关闭子进程输入输出流、终止本次命令拥有的进程及其子进程（先 {@code destroy}
 *       后 {@code destroyForcibly}，有限等待），并有限等待读流线程结束，避免 Windows 上残留
 *       进程或管道句柄占用临时目录（{@link #execute}）。</li>
 *   <li><b>读独立工作目录</b>：{@code ProcessBuilder.directory(repoDir)}，并剥离子进程环境中的
 *       {@code GIT_*} 变量，防止外部 {@code GIT_DIR}/{@code GIT_WORK_TREE} 把操作引向别的目录
 *       （{@link #execute}）。</li>
 *   <li><b>ref / commit-ish 校验</b>：{@code mergeFfOnly} / {@code worktreeAdd} / {@code revParse}
 *       经 {@link #requireSafeCommitish}——只接受 {@code [A-Za-z0-9._/-]} 且不以 {@code -} 开头，
 *       杜绝把 ref 位置换成选项（如 {@code --upload-pack=...}）的参数注入。</li>
 * </ul>
 *
 * <p>本类不可变，实例可并发复用；同一仓库的写命令互斥由调用方保证（docs/01 §5「本地仓库互斥锁」）。
 */
public class GitCli {

    /** 每条命令的默认独立超时（docs/00 ADR-006「独立工作目录和超时」）。 */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    /** 超时终止进程的宽限时长：先 destroy，仍不退出再 destroyForcibly。 */
    public static final Duration DESTROY_GRACE = Duration.ofSeconds(5);

    private static final String GIT_EXECUTABLE = "git";

    /** 全局选项：status 只读化，不抢 optional index 锁，避免与调用方进程互踩。 */
    private static final String FLAG_NO_OPTIONAL_LOCKS = "--no-optional-locks";

    /** 安全选项：提交不触发任何 hook（docs/01 §3「禁用自动 hooks」）。 */
    private static final String FLAG_NO_VERIFY = "--no-verify";

    /** 安全选项：merge 只允许快进，非快进由 git 主动失败并中止。 */
    private static final String FLAG_FF_ONLY = "--ff-only";

    private static final String FLAG_VERIFY = "--verify";
    private static final String FLAG_QUIET = "--quiet";

    /** rev-parse 后缀：把结果强制收敛为 commit 对象（而非 tree/blob/tag 对象名）。 */
    private static final String COMMIT_OBJECT_SUFFIX = "^{commit}";

    /** 需从子进程环境剥离的前缀：GIT_DIR/GIT_WORK_TREE/GIT_INDEX_FILE 等会把 git 指向别处。 */
    private static final String ENV_SANITIZE_PREFIX = "GIT_";

    /** ref/commit-ish 白名单：字母数字点下划线斜杠，杜绝空格、选项、glob 与换行。 */
    private static final Pattern SAFE_COMMITISH = Pattern.compile("[A-Za-z0-9._/-]+");

    private static final String HEAD_REF = "HEAD";
    private static final String SUBCOMMAND_ADD = "add";
    private static final String SUBCOMMAND_COMMIT = "commit";
    private static final String SUBCOMMAND_MERGE = "merge";
    private static final String SUBCOMMAND_REV_PARSE = "rev-parse";
    private static final String SUBCOMMAND_STATUS = "status";
    private static final String SUBCOMMAND_WORKTREE = "worktree";
    private static final String SUBCOMMAND_INIT = "init";
    private static final String SUBCOMMAND_CONFIG = "config";

    /** {@code git config} 的作用域选项：写入只落在当前仓库的本地配置。 */
    private static final String FLAG_LOCAL = "--local";

    private static final String CONFIG_KEY_USER_NAME = "user.name";
    private static final String CONFIG_KEY_USER_EMAIL = "user.email";

    /** 首次绑定自动初始化身份时的缺省提交者名称（bind 命令与同步引擎的共享约定）。 */
    public static final String DEFAULT_IDENTITY_NAME = "SpecFerry Agent";

    /** 首次绑定自动初始化身份时的缺省提交者邮箱。 */
    public static final String DEFAULT_IDENTITY_EMAIL = "agent@local";

    /** {@code rev-parse --verify --quiet} 在 ref 无法解析（典型：尚无提交的空仓库）时的退出码。 */
    private static final int EXIT_CODE_UNRESOLVED_REF = 1;

    /** {@code git config <key>} 在键未设置时的退出码。 */
    private static final int EXIT_CODE_UNSET_CONFIG = 1;

    /** 读取子进程输出的后台线程名前缀（守护线程，随 JVM 退出）。 */
    private static final String READER_THREAD_PREFIX = "specferry-git-reader-";

    /** 等待读流线程结束的有限时长（毫秒）：超时后关闭管道兜底，避免残留线程占用句柄。 */
    private static final long READER_JOIN_TIMEOUT_MILLIS = 5_000L;

    /** 回收进程树时轮询存活状态的间隔（毫秒）。 */
    private static final long EXIT_POLL_INTERVAL_MILLIS = 20L;

    /** 使用 JDK 内置 System.Logger 记录 git 二进制路径/退出状态与回收告警，不引入第三方依赖。 */
    private static final System.Logger LOG = System.getLogger(GitCli.class.getName());

    private final Path repoDir;
    private final Duration timeout;

    /**
     * 构造适配器。
     *
     * @param repoDir 仓库根目录（用户确认的可信目录，docs/01 §3）；必须已存在且为目录
     * @param timeout 每条命令的独立超时；必须为正
     */
    public GitCli(Path repoDir, Duration timeout) {
        Objects.requireNonNull(repoDir, "repoDir must not be null");
        Objects.requireNonNull(timeout, "timeout must not be null");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout 必须为正时长: " + timeout);
        }
        Path normalized = repoDir.toAbsolutePath().normalize();
        // 仓库路径由调用方确认为可信目录；这里只做存在性校验，可信性校验不归本适配器
        if (!Files.isDirectory(normalized)) {
            throw new IllegalArgumentException("repoDir 必须是已存在的目录: " + repoDir);
        }
        this.repoDir = normalized;
        this.timeout = timeout;
    }

    /**
     * 以默认超时（{@link #DEFAULT_TIMEOUT}）构造适配器。
     *
     * @param repoDir 仓库根目录（用户确认的可信目录）
     */
    public GitCli(Path repoDir) {
        this(repoDir, DEFAULT_TIMEOUT);
    }

    /**
     * 自检：{@code git --version}（docs/00 ADR-006「未装 Git 时……禁用提交同步并指引安装」）。
     *
     * <p>与仓库内容无关，只在仓库目录下执行一次；git 缺失或不可执行时抛
     * {@link GitCommandException}（退出码哨兵 {@code EXIT_CODE_LAUNCH_FAILED}）。
     *
     * @return git 版本输出（如 {@code git version 2.54.0.windows.1}）
     */
    public String version() {
        return run(argv("--version")).stdout().strip();
    }

    /**
     * 工作树状态：{@code git --no-optional-locks status --porcelain}。
     *
     * <p>{@code --no-optional-locks} 让只读命令不抢 optional index 锁（docs/01 §5「检查状态」）。
     * 每行一条变更（如 {@code ?? new.txt}、{@code M  old.txt}），干净时为空白字符串。
     *
     * @return porcelain 原始输出（可能为空白）
     */
    public String statusPorcelain() {
        return run(argv(FLAG_NO_OPTIONAL_LOCKS, SUBCOMMAND_STATUS, "--porcelain")).stdout();
    }

    /**
     * 工作树是否干净：{@link #statusPorcelain()} 为空白即干净。
     *
     * @return true 表示无任何未提交/未跟踪变更
     */
    public boolean isClean() {
        return statusPorcelain().isBlank();
    }

    /**
     * 当前 HEAD：{@code git rev-parse --verify --quiet HEAD}。
     *
     * <p><b>契约（约定一种，见 docs 任务决定）</b>：仓库尚无提交（unborn HEAD）时返回
     * {@link Optional#empty()}；git 环境故障（非仓库、仓库损坏、超时）抛
     * {@link GitCommandException}。判定依据：{@code --quiet} 下 ref 无法解析的退出码是 1，
     * 仓库级错误是 128。
     *
     * @return HEAD 的完整对象名；无提交时为空
     */
    public Optional<String> head() {
        List<String> argv = argv(SUBCOMMAND_REV_PARSE, FLAG_VERIFY, FLAG_QUIET, HEAD_REF);
        GitResult result = execute(argv);
        if (result.exitCode() == EXIT_CODE_UNRESOLVED_REF) {
            return Optional.empty();
        }
        if (result.exitCode() != 0) {
            throw GitCommandException.nonZeroExit(argv, result.exitCode(), result.stderr());
        }
        return Optional.of(result.stdout().strip());
    }

    /**
     * 提交全部变更：{@code git add -A} + {@code git commit -m <msg> --no-verify}。
     *
     * <p><b>空变更跳过</b>：先查 {@link #isClean()}，干净则直接返回，不发 commit
     * （空变更会让 commit 以非零码失败）。注意 {@code add -A} 会把新增、修改、删除全部纳入。
     *
     * <p>安全：commit 带 {@code --no-verify} 禁用自动 hooks（docs/01 §3）；提交信息作为单个
     * 参数元素传入，不经 shell，内容任意（含空格、引号、连字符开头）都不会变成选项。
     *
     * @param message 提交信息；不得为空白
     */
    public void commitAll(String message) {
        Objects.requireNonNull(message, "message must not be null");
        if (message.isBlank()) {
            throw new IllegalArgumentException("提交信息不得为空白");
        }
        if (isClean()) {
            return;
        }
        run(argv(SUBCOMMAND_ADD, "-A"));
        run(argv(SUBCOMMAND_COMMIT, "-m", message, FLAG_NO_VERIFY));
    }

    /**
     * 只允许快进的合并：{@code git merge --ff-only <commitish>}。
     *
     * <p><b>非快进失败</b>：分叉时 git 主动失败并中止，本方法抛 {@link GitCommandException}，
     * 消息含 git 原始 stderr 摘要（docs/01 §5「快进到 C」「禁止 reset --hard」）。
     * merge 属本地操作，不触发任何网络命令；已最新时安静成功。
     *
     * @param commitish 目标提交（分支名、tag、完整对象名等），经 {@link #requireSafeCommitish} 校验
     */
    public void mergeFfOnly(String commitish) {
        String ref = requireSafeCommitish(commitish);
        run(argv(SUBCOMMAND_MERGE, FLAG_FF_ONLY, ref));
    }

    /**
     * 建隔离工作树：{@code git worktree add <dir> <commitish>}（docs/01 §5「在临时 worktree
     * 基于 H 生成 C」）。
     *
     * <p>commitish 为提交对象名时以 detached HEAD 检出。目标目录由调用方创建与清理生命周期负责；
     * git 要求目标目录不存在或为空，否则失败。与主仓共享对象库：worktree 里的提交
     * 在主仓 {@link #revParse} 立即可见。
     *
     * @param dir       新工作树目录（绝对化后作为单个参数元素传入，不做 shell 解释）
     * @param commitish 检出基点，经 {@link #requireSafeCommitish} 校验
     */
    public void worktreeAdd(Path dir, String commitish) {
        Objects.requireNonNull(dir, "dir must not be null");
        String ref = requireSafeCommitish(commitish);
        run(argv(SUBCOMMAND_WORKTREE, "add", absolute(dir), ref));
    }

    /**
     * 移除工作树：{@code git worktree remove <dir>}。
     *
     * <p><b>不传 {@code --force}</b>：工作树还有未提交变更时 git 会拒绝——这是有意保留的
     * 安全行为，丢弃变更必须由调用方显式决定。目录不存在时由 git 报错。
     *
     * @param dir 要移除的工作树目录
     */
    public void worktreeRemove(Path dir) {
        Objects.requireNonNull(dir, "dir must not be null");
        run(argv(SUBCOMMAND_WORKTREE, "remove", absolute(dir)));
    }

    /**
     * 解析为 commit 对象名：{@code git rev-parse --verify <commitish>^{commit}}。
     *
     * <p>{@code ^{commit}} 后缀拼在校验通过的 commitish 之后，强制结果为一个 commit
     *（分支名、tag、对象名皆可）；无法解析为 commit 时抛 {@link GitCommandException}。
     *
     * @param commitish 待解析引用，经 {@link #requireSafeCommitish} 校验
     * @return 完整 commit 对象名
     */
    public String revParse(String commitish) {
        String ref = requireSafeCommitish(commitish);
        return run(argv(SUBCOMMAND_REV_PARSE, FLAG_VERIFY, ref + COMMIT_OBJECT_SUFFIX)).stdout().strip();
    }

    /**
     * 初始化仓库：{@code git init}。
     *
     * <p>幂等：目录已是仓库时 git 输出「Reinitialized existing Git repository」并以 0 退出，
     * 不改动既有配置与历史。是否需要调用（目录无 {@code .git} 时）由调用方判断。
     *
     * <p>共享约定：{@code bind} 命令与同步引擎在「本地目录尚不是 Git 仓库」时先调用本方法，
     * 随后调用 {@link #ensureLocalIdentity()} 保证缺省提交者身份，再做首次提交。
     */
    public void init() {
        run(argv(SUBCOMMAND_INIT));
    }

    /**
     * 把路径从 Git 索引中移除但保留工作区文件（{@code git rm -r --cached -- <path>}）。
     *
     * <p>用于落实 docs/01 §3「.specferry/local/ 全部忽略」：本机绑定游标曾被提交进历史时，
     * 候选提交以本方法解除跟踪并配合 .gitignore，文件保留在磁盘、不再进入后续提交。
     * path 由调用方传固定字面量（如 {@code .specferry}），不接受用户输入。
     *
     * <p>幂等：路径本来未被跟踪时（git 以 exit=128「did not match any」拒绝）静默返回。
     */
    public void untrackPath(String path) {
        try {
            run(argv("rm", "-r", "--cached", "--quiet", "--", path));
        } catch (GitCommandException e) {
            if (!String.valueOf(e.getMessage()).contains("did not match")) {
                throw e;
            }
        }
    }

    /**
     * 保证仓库存在提交者身份：{@code user.name} / {@code user.email} 任一在全局与本地配置都
     * 缺省时，以 {@code git config --local} 写入 {@link #DEFAULT_IDENTITY_NAME} 与
     * {@link #DEFAULT_IDENTITY_EMAIL}。
     *
     * <p>只写 {@code --local}（当前仓库的 {@code .git/config}），绝不改写全局或系统配置；
     * 已有任一作用域提供身份时不覆盖用户既有配置。读取用合并视图（{@code git config <key>}），
     * 键未设置按退出码 1 识别（{@link #EXIT_CODE_UNSET_CONFIG}）。
     */
    public void ensureLocalIdentity() {
        if (isConfigUnset(CONFIG_KEY_USER_NAME)) {
            run(argv(SUBCOMMAND_CONFIG, FLAG_LOCAL, CONFIG_KEY_USER_NAME, DEFAULT_IDENTITY_NAME));
        }
        if (isConfigUnset(CONFIG_KEY_USER_EMAIL)) {
            run(argv(SUBCOMMAND_CONFIG, FLAG_LOCAL, CONFIG_KEY_USER_EMAIL, DEFAULT_IDENTITY_EMAIL));
        }
    }

    /** 键在合并视图中是否未设置：退出码 1 或输出空白都视为未设置；其他非零退出码按命令失败抛出。 */
    private boolean isConfigUnset(String key) {
        List<String> argv = argv(SUBCOMMAND_CONFIG, key);
        GitResult result = execute(argv);
        if (result.exitCode() == EXIT_CODE_UNSET_CONFIG) {
            return true;
        }
        if (result.exitCode() != 0) {
            throw GitCommandException.nonZeroExit(argv, result.exitCode(), result.stderr());
        }
        return result.stdout().strip().isEmpty();
    }

    /**
     * 执行一条完整命令（argv[0] 必须是 {@code git}）并返回结果；非零退出码不在此抛出，
     * 由调用方决定语义（如 {@link #head()} 对 unborn HEAD 的特殊处理）。
     *
     * <p>包内可见供测试直接驱动：超时用例注入极小超时并执行 {@code git hash-object --stdin}
     * （纯 stdin 过滤、无副作用、永不退出）来验证「超时 → destroy + 异常」全链路。
     *
     * <p>安全：无 shell——argv 原样交给操作系统；工作目录固定为仓库根；剥离环境变量中的
     * {@code GIT_*}；stdout/stderr 由守护线程随时排空，避免管道写满导致死锁。
     *
     * @param argv 完整参数数组（含程序名 git）
     * @return 命令结果（退出码 + stdout + stderr）
     * @throws GitCommandException 超时、进程未启动、输出读取失败
     */
    GitResult execute(List<String> argv) {
        if (argv == null || argv.isEmpty() || !GIT_EXECUTABLE.equals(argv.get(0))) {
            throw new IllegalArgumentException("argv 必须以 '" + GIT_EXECUTABLE + "' 开头: " + argv);
        }
        ProcessBuilder builder = new ProcessBuilder(argv);
        // 读独立工作目录：所有命令固定在仓库根执行
        builder.directory(repoDir.toFile());
        builder.redirectErrorStream(false);
        // 剥离 GIT_* 环境变量：外部 GIT_DIR/GIT_WORK_TREE 会劫持命令目标，属参数注入面
        builder.environment().keySet().removeIf(name -> name.startsWith(ENV_SANITIZE_PREFIX));

        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw GitCommandException.launchFailed(argv, e);
        }
        logStart(process, argv);

        ByteArrayOutputStream stdout = new ByteArrayOutputStream(4096);
        ByteArrayOutputStream stderr = new ByteArrayOutputStream(4096);
        AtomicReference<IOException> readFailure = new AtomicReference<>();
        Thread stdoutReader = drain(process.getInputStream(), stdout, readFailure, "stdout");
        Thread stderrReader = drain(process.getErrorStream(), stderr, readFailure, "stderr");
        stdoutReader.start();
        stderrReader.start();

        boolean finished;
        try {
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            // 中断/取消：先完整回收进程树、关闭流并有限等待读线程，再恢复中断标记抛出
            cleanupAfterAbort(process, stdoutReader, stderrReader);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 git 进程退出时被中断: " + argv, e);
        }
        if (!finished) {
            // 超时：同样回收本次命令拥有的进程树与子进程，关闭管道，避免 Windows 句柄残留
            cleanupAfterAbort(process, stdoutReader, stderrReader);
            throw GitCommandException.timedOut(argv, timeout);
        }
        // 正常退出：关闭子进程 stdin，有限等待读流线程结束
        closeQuietly(process.getOutputStream());
        boolean readersDone = joinBounded(READER_JOIN_TIMEOUT_MILLIS, stdoutReader, stderrReader);
        if (!readersDone) {
            // 进程已退出但读线程仍阻塞（典型：子进程继承管道句柄）：关闭管道释放句柄后有限等待
            LOG.log(System.Logger.Level.WARNING, "git 读流线程未在限定时间内结束，关闭管道兜底: " + argv);
            closeQuietly(process.getInputStream());
            closeQuietly(process.getErrorStream());
            joinBounded(READER_JOIN_TIMEOUT_MILLIS, stdoutReader, stderrReader);
        }
        int exitCode = process.exitValue();
        logExit(process, exitCode, argv);
        if (readersDone && readFailure.get() != null) {
            throw GitCommandException.readFailed(argv, readFailure.get());
        }
        return new GitResult(exitCode,
                stdout.toString(StandardCharsets.UTF_8),
                stderr.toString(StandardCharsets.UTF_8));
    }

    /** 组装完整参数数组：{@code [git, args...]}，每个元素独立传递，无 shell。 */
    private static List<String> argv(String... args) {
        List<String> argv = new ArrayList<>(args.length + 1);
        argv.add(GIT_EXECUTABLE);
        Collections.addAll(argv, args);
        return List.copyOf(argv);
    }

    /** 执行并要求退出码为 0，否则抛 {@link GitCommandException}（消息含 stderr 摘要）。 */
    private GitResult run(List<String> argv) {
        GitResult result = execute(argv);
        if (result.exitCode() != 0) {
            throw GitCommandException.nonZeroExit(argv, result.exitCode(), result.stderr());
        }
        return result;
    }

    /**
     * ref/commit-ish 白名单校验（docs/01 §3「校验 ref」）：只接受 {@code [A-Za-z0-9._/-]}
     * 且不以 {@code -} 开头——后者同时挡掉一切 git 选项（如 {@code --upload-pack=...}），
     * 空格不在白名单内，带空格的注入串（{@code origin/main --upload-pack=evil}）必然失败。
     */
    private static String requireSafeCommitish(String commitish) {
        if (commitish == null || commitish.isBlank()) {
            throw new IllegalArgumentException("commitish 不得为空白");
        }
        if (commitish.startsWith("-") || !SAFE_COMMITISH.matcher(commitish).matches()) {
            throw new IllegalArgumentException(
                    "commitish 只允许 [A-Za-z0-9._/-] 且不得以 '-' 开头，拒绝: " + commitish);
        }
        return commitish;
    }

    /** 绝对化并规范化路径，作为单个参数元素传入。 */
    private static String absolute(Path dir) {
        return dir.toAbsolutePath().normalize().toString();
    }

    /** 启动一个守护线程持续排空子进程流，避免管道缓冲区写满后子进程阻塞。 */
    private static Thread drain(InputStream input, ByteArrayOutputStream buffer,
                                AtomicReference<IOException> failure, String name) {
        Thread reader = new Thread(() -> {
            try (InputStream stream = input) {
                stream.transferTo(buffer);
            } catch (IOException e) {
                failure.compareAndSet(null, e);
            }
        }, READER_THREAD_PREFIX + name);
        reader.setDaemon(true);
        return reader;
    }

    /**
     * 超时/中断后的完整回收：关闭子进程输入输出流 → 终止本次命令拥有的进程及其子进程
     * （先 destroy，宽限期内不退出再 destroyForcibly，有限等待）→ 关闭 stdout/stderr 管道 →
     * 有限等待读流线程结束。Windows 上 launcher（如 Git/cmd/git.exe）会派生真实 git 子进程，
     * 必须连子进程一起回收，否则残留句柄会导致临时目录无法重命名/删除。
     */
    private static void cleanupAfterAbort(Process process, Thread... readers) {
        // 清理期间不响应中断，保证回收动作完整执行；结束时恢复原中断标记
        boolean interrupted = Thread.interrupted();
        try {
            // 关闭 stdin 发送 EOF，部分命令（如 hash-object --stdin）可借此尽快退出
            closeQuietly(process.getOutputStream());
            terminateProcessTree(process);
        } finally {
            closeQuietly(process.getInputStream());
            closeQuietly(process.getErrorStream());
            closeQuietly(process.getOutputStream());
            joinBounded(READER_JOIN_TIMEOUT_MILLIS, readers);
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 终止本次命令拥有的进程树：先快照 {@link ProcessHandle#descendants()}（父进程退出后子进程会被
     * 重挂，事后再查会遗漏），对子进程与直接进程统一先 destroy，宽限期内未退出再 destroyForcibly，
     * 每次终止都有有限等待；最后等待直接 Process 退出以完成回收。
     */
    private static void terminateProcessTree(Process process) {
        List<ProcessHandle> targets = new ArrayList<>();
        try (Stream<ProcessHandle> descendants = process.toHandle().descendants()) {
            descendants.forEach(targets::add);
        } catch (RuntimeException e) {
            // 某些平台/安全策略可能不支持枚举子进程：仍继续终止直接进程
            LOG.log(System.Logger.Level.DEBUG, "枚举 git 子进程失败: " + e);
        }
        targets.add(process.toHandle());

        for (ProcessHandle handle : targets) {
            if (handle.isAlive()) {
                handle.destroy();
            }
        }
        boolean allExited = awaitAllExit(targets, DESTROY_GRACE.toMillis());
        if (!allExited) {
            for (ProcessHandle handle : targets) {
                if (handle.isAlive()) {
                    handle.destroyForcibly();
                }
            }
            allExited = awaitAllExit(targets, DESTROY_GRACE.toMillis());
        }

        try {
            if (!process.waitFor(DESTROY_GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(DESTROY_GRACE.toMillis(), TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }

        if (!allExited) {
            List<ProcessHandle> survivors = targets.stream().filter(ProcessHandle::isAlive).toList();
            if (!survivors.isEmpty()) {
                LOG.log(System.Logger.Level.WARNING, "git 进程树终止后仍有残留进程: " + survivors);
            }
        }
    }

    /** 有限等待一组进程句柄全部退出；超时或被中断返回 false。 */
    private static boolean awaitAllExit(List<ProcessHandle> targets, long timeoutMillis) {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (true) {
            boolean allExited = true;
            for (ProcessHandle handle : targets) {
                if (handle.isAlive()) {
                    allExited = false;
                    break;
                }
            }
            if (allExited) {
                return true;
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0) {
                return false;
            }
            long sleepMillis = Math.min(EXIT_POLL_INTERVAL_MILLIS,
                    Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
            try {
                Thread.sleep(sleepMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /** 有限等待读流线程结束；全部在时限内结束返回 true，超时或被中断返回 false。 */
    private static boolean joinBounded(long timeoutMillis, Thread... threads) {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        boolean allFinished = true;
        for (Thread thread : threads) {
            if (thread == null || !thread.isAlive()) {
                continue;
            }
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMillis <= 0) {
                allFinished = false;
                continue;
            }
            try {
                thread.join(remainingMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (thread.isAlive()) {
                allFinished = false;
            }
        }
        return allFinished;
    }

    /** 静默关闭子进程流（忽略关闭异常）。 */
    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "关闭 git 子进程流失败: " + e);
        }
    }

    /** 调试日志：记录实际使用的 git 二进制路径与参数，便于区分不同 Git 入口。 */
    private static void logStart(Process process, List<String> argv) {
        if (LOG.isLoggable(System.Logger.Level.DEBUG)) {
            String binary = process.info().command().orElse(GIT_EXECUTABLE);
            LOG.log(System.Logger.Level.DEBUG, "git 命令启动: binary=" + binary + ", argv=" + argv);
        }
    }

    /** 调试日志：记录实际使用的 git 二进制路径与退出状态。 */
    private static void logExit(Process process, int exitCode, List<String> argv) {
        if (LOG.isLoggable(System.Logger.Level.DEBUG)) {
            String binary = process.info().command().orElse(GIT_EXECUTABLE);
            LOG.log(System.Logger.Level.DEBUG, "git 命令退出: binary=" + binary + ", exit=" + exitCode
                    + ", argv=" + argv);
        }
    }

    /** 一次命令执行的结果。 */
    private record GitResult(int exitCode, String stdout, String stderr) {
    }
}
