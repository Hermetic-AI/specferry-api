package io.specferry.adapters.git;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * {@link GitCli} 测试：每个用例用 {@link TempDir} 建临时真实仓库（夹具初始化允许直接以参数数组
 * 跑一次 git init / config / checkout 等，不走适配器命令白名单）。
 *
 * <p>覆盖：version 自检、构造器校验、status 三态、空仓库 head 契约、commitAll 捕获新增/修改/删除
 * 与空变更跳过、merge --ff-only 快进与非快进失败（工作树不动）、worktree 往返与主仓可见性、
 * commitish 注入拒绝、命令以参数数组执行（经异常命令摘要断言）、真实超时（极小超时 +
 * {@code git hash-object --stdin} 这种无害阻塞命令）。
 */
class GitCliTest {

    /** 常规命令超时：本地临时仓库的命令都在秒级以内。 */
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    /** 超时用例的极小超时：hash-object --stdin 永远等 stdin EOF，必然触发。 */
    private static final Duration TIMEOUT_TINY = Duration.ofMillis(300);

    /** 本地仓库夹具的提交者身份（只写仓库本地配置，不动全局）。 */
    private static final String FIXTURE_USER_NAME = "specferry-test";
    private static final String FIXTURE_USER_EMAIL = "specferry-test@example.invalid";

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // version 自检与构造器校验
    // ------------------------------------------------------------------

    @Test
    void version_selfCheckReportsGitVersion() {
        Path repo = initRepo();
        GitCli cli = new GitCli(repo);

        assertThat(cli.version()).contains("git version");
    }

    @Test
    void constructor_rejectsMissingDirectoryFileOrNullTimeout() throws IOException {
        assertThatThrownBy(() -> new GitCli(tempDir.resolve("missing"), TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("repoDir");

        Path file = Files.createFile(tempDir.resolve("plain-file.txt"));
        assertThatThrownBy(() -> new GitCli(file, TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("repoDir");

        assertThatThrownBy(() -> new GitCli(tempDir, null))
                .isInstanceOf(NullPointerException.class);

        assertThatThrownBy(() -> new GitCli(tempDir, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeout");

        assertThatThrownBy(() -> new GitCli(tempDir, Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeout");
    }

    // ------------------------------------------------------------------
    // status 三态
    // ------------------------------------------------------------------

    @Test
    void statusPorcelain_distinguishesCleanUntrackedAndModified() {
        Path repo = initRepo();
        GitCli cli = new GitCli(repo, TIMEOUT);

        // 干净
        assertThat(cli.statusPorcelain()).isBlank();
        assertThat(cli.isClean()).isTrue();

        // 新文件
        write(repo, "new.txt", "hello");
        assertThat(cli.statusPorcelain()).contains("?? new.txt");
        assertThat(cli.isClean()).isFalse();

        // 提交后回到干净
        cli.commitAll("新增 new.txt");
        assertThat(cli.statusPorcelain()).isBlank();

        // 修改
        write(repo, "new.txt", "changed");
        assertThat(cli.statusPorcelain()).contains(" M new.txt");
        assertThat(cli.isClean()).isFalse();

        cli.commitAll("修改 new.txt");
        assertThat(cli.isClean()).isTrue();
    }

    // ------------------------------------------------------------------
    // head：空仓库契约 + 首次提交后稳定
    // ------------------------------------------------------------------

    @Test
    void head_emptyRepoReturnsEmptyThenStableAfterFirstCommit() {
        Path repo = initRepo();
        GitCli cli = new GitCli(repo, TIMEOUT);

        assertThat(cli.head()).isEmpty();

        write(repo, "a.txt", "1");
        cli.commitAll("初始提交");

        String head = cli.head().orElseThrow();
        assertThat(head).isNotBlank();
        // 稳定：两次调用一致，且与夹具 rev-parse 一致
        assertThat(cli.head()).contains(head);
        assertThat(head).isEqualTo(gitOut(repo, "rev-parse", "HEAD"));
    }

    // ------------------------------------------------------------------
    // commitAll
    // ------------------------------------------------------------------

    @Test
    void commitAll_capturesAddModifyAndDelete() {
        Path repo = initRepo();
        GitCli cli = new GitCli(repo, TIMEOUT);

        write(repo, "a.txt", "v1");
        cli.commitAll("A");

        String headAfterA = cli.head().orElseThrow();

        // 新增 b.txt、修改后删除 a.txt，全部纳入一次提交
        write(repo, "b.txt", "new");
        write(repo, "a.txt", "v2");
        deleteQuietly(repo.resolve("a.txt"));
        assertThat(cli.isClean()).isFalse();

        cli.commitAll("B：新增 b，删除 a");

        assertThat(cli.isClean()).isTrue();
        assertThat(repo.resolve("a.txt")).doesNotExist();
        assertThat(repo.resolve("b.txt")).hasContent("new");
        assertThat(cli.head().orElseThrow()).isNotEqualTo(headAfterA);
        assertThat(gitOut(repo, "log", "-1", "--pretty=%s")).isEqualTo("B：新增 b，删除 a");
    }

    @Test
    void commitAll_skipsWhenNothingToCommit() {
        Path repo = initRepo();
        GitCli cli = new GitCli(repo, TIMEOUT);
        write(repo, "a.txt", "1");
        cli.commitAll("A");

        String headBefore = cli.head().orElseThrow();
        cli.commitAll("空变更不应产生提交");

        assertThat(cli.head()).contains(headBefore);
        assertThat(gitOut(repo, "rev-list", "--count", "HEAD")).isEqualTo("1");
        assertThat(cli.isClean()).isTrue();
    }

    // ------------------------------------------------------------------
    // merge --ff-only
    // ------------------------------------------------------------------

    @Test
    void mergeFfOnly_fastForwardsToTarget() {
        Path repo = initRepo();
        GitCli cli = new GitCli(repo, TIMEOUT);

        write(repo, "a.txt", "1");
        cli.commitAll("A");

        runGit(repo, "checkout", "-b", "feature");
        write(repo, "b.txt", "2");
        cli.commitAll("B");
        String featureHead = cli.head().orElseThrow();

        runGit(repo, "checkout", "main");
        cli.mergeFfOnly("feature");

        assertThat(cli.head()).contains(featureHead);
        assertThat(cli.isClean()).isTrue();
        assertThat(repo.resolve("b.txt")).hasContent("2");
    }

    @Test
    void mergeFfOnly_nonFastForwardFailsAndLeavesWorktreeUntouched() {
        Path repo = initRepo();
        GitCli cli = new GitCli(repo, TIMEOUT);

        write(repo, "a.txt", "1");
        cli.commitAll("A");
        runGit(repo, "checkout", "-b", "feature");

        // main 前进到 B
        runGit(repo, "checkout", "main");
        write(repo, "a.txt", "2");
        cli.commitAll("B");
        String mainHead = cli.head().orElseThrow();

        // feature 分叉出 D
        runGit(repo, "checkout", "feature");
        write(repo, "c.txt", "c");
        cli.commitAll("D");

        runGit(repo, "checkout", "main");

        assertThatThrownBy(() -> cli.mergeFfOnly("feature"))
                .isInstanceOf(GitCommandException.class)
                .hasMessageContaining("fast-forward")
                .extracting(e -> ((GitCommandException) e).getExitCode())
                .isEqualTo(128);

        // 工作树未被动：干净、HEAD 仍是 B、a.txt 仍是 main 的内容、feature 的 c.txt 未出现
        assertThat(cli.isClean()).isTrue();
        assertThat(cli.head()).contains(mainHead);
        assertThat(repo.resolve("a.txt")).hasContent("2");
        assertThat(repo.resolve("c.txt")).doesNotExist();
    }

    // ------------------------------------------------------------------
    // worktree 隔离工作树
    // ------------------------------------------------------------------

    @Test
    void worktree_addCommitRemove_roundTripVisibleFromMainRepo() {
        Path repo = initRepo();
        GitCli cli = new GitCli(repo, TIMEOUT);
        write(repo, "a.txt", "1");
        cli.commitAll("A");
        String base = cli.head().orElseThrow();

        Path candidate = tempDir.resolve("wt-candidate");
        cli.worktreeAdd(candidate, base);

        // 在隔离工作树中构建候选提交（docs/01 §5）
        GitCli candidateCli = new GitCli(candidate, TIMEOUT);
        assertThat(candidateCli.isClean()).isTrue();
        write(candidate, "candidate.txt", "hello");
        candidateCli.commitAll("worktree 候选提交");
        String candidateHead = candidateCli.head().orElseThrow();
        assertThat(candidateHead).isNotEqualTo(base);

        // 主仓对象库立即可见；主仓 HEAD 不受影响
        assertThat(cli.revParse(candidateHead)).isEqualTo(candidateHead);
        assertThat(cli.head()).contains(base);

        // 提交后工作树干净，无需 --force 即可移除
        cli.worktreeRemove(candidate);
        assertThat(candidate).doesNotExist();
        // 对象仍在主仓
        assertThat(cli.revParse(candidateHead)).isEqualTo(candidateHead);
    }

    // ------------------------------------------------------------------
    // ref/commitish 校验：参数注入在执行前被拒绝
    // ------------------------------------------------------------------

    @Test
    void commitish_injectionRejectedBeforeAnyExecution() {
        Path repo = initRepo();
        GitCli cli = new GitCli(repo, TIMEOUT);
        Path worktree = tempDir.resolve("wt-never-created");

        // ref 位置被塞入选项（带空格）→ 白名单拒绝
        assertThatThrownBy(() -> cli.revParse("origin/main --upload-pack=evil"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--upload-pack=evil");
        // 以 '-' 开头的“ref”实为选项 → 拒绝
        assertThatThrownBy(() -> cli.mergeFfOnly("--upload-pack=evil"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--upload-pack=evil");
        assertThatThrownBy(() -> cli.worktreeAdd(worktree, "-b evil"))
                .isInstanceOf(IllegalArgumentException.class);
        // 换行/其他字符不在白名单
        assertThatThrownBy(() -> cli.revParse("HEAD\n--upload-pack=x"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cli.revParse(""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cli.revParse(null))
                .isInstanceOf(IllegalArgumentException.class);

        // 拒绝发生在执行之前：worktree 目录未被创建
        assertThat(worktree).doesNotExist();
    }

    // ------------------------------------------------------------------
    // 命令以参数数组执行：经失败命令的异常命令摘要断言真实 argv
    // ------------------------------------------------------------------

    @Test
    void execute_argvArrayProvenViaFailingCommand() throws IOException {
        // 非仓库目录：status 必然失败，异常携带完整参数数组
        Path plain = Files.createDirectory(tempDir.resolve("plain-dir"));
        GitCli plainCli = new GitCli(plain, TIMEOUT);

        assertThatThrownBy(() -> plainCli.statusPorcelain())
                .isInstanceOfSatisfying(GitCommandException.class, e -> {
                    assertThat(e.getCommand()).containsExactly(
                            "git", "--no-optional-locks", "status", "--porcelain");
                    assertThat(e.getExitCode()).isEqualTo(128);
                    assertThat(e.getStderrSummary()).contains("not a git repository");
                });

        // 未知引用：rev-parse 的参数数组同样可断言
        Path repo = initRepo();
        GitCli cli = new GitCli(repo, TIMEOUT);
        assertThatThrownBy(() -> cli.revParse("no-such-branch"))
                .isInstanceOfSatisfying(GitCommandException.class, e -> {
                    assertThat(e.getCommand()).containsExactly(
                            "git", "rev-parse", "--verify", "no-such-branch^{commit}");
                    assertThat(e.getStderrSummary()).isNotBlank();
                });
    }

    // ------------------------------------------------------------------
    // 真实超时：极小超时 + 无害阻塞命令（hash-object --stdin 永等 stdin EOF）
    // ------------------------------------------------------------------

    @Test
    void execute_timeoutDestroysProcessAndThrows() throws IOException {
        Path repo = initRepo();
        GitCli cli = new GitCli(repo, TIMEOUT_TINY);

        // 连续多轮超时（20 轮，每轮 300ms 上限）：每轮都要回收进程树与管道，不能累积残留进程/句柄
        for (int round = 0; round < 20; round++) {
            assertThatThrownBy(() -> cli.execute(List.of("git", "hash-object", "--stdin")))
                    .isInstanceOfSatisfying(GitCommandException.class, e -> {
                        assertThat(e.getExitCode()).isEqualTo(GitCommandException.EXIT_CODE_TIMED_OUT);
                        assertThat(e.getCommand()).containsExactly("git", "hash-object", "--stdin");
                        assertThat(e.getMessage()).contains("超时");
                    });
        }

        // 超时后紧接着再次执行正常命令，应不受前序回收影响
        GitCli normal = new GitCli(repo, TIMEOUT);
        assertThat(normal.version()).contains("git version");
        assertThat(normal.statusPorcelain()).isBlank();

        // 原清理断言加强：测试仓库目录可立即重命名并删除（Windows 上句柄未释放会直接失败）
        assertDirectoryReleasable(repo);
    }

    @Test
    void execute_normalExitReleasesDirectoryForImmediateRenameAndDelete() throws IOException {
        Path repo = initRepo();
        GitCli cli = new GitCli(repo, TIMEOUT);

        assertThat(cli.version()).contains("git version");
        write(repo, "a.txt", "1");
        cli.commitAll("正常退出");
        assertThat(cli.head()).isPresent();
        assertThat(cli.isClean()).isTrue();

        // 正常退出后同样不得残留管道句柄或子进程
        assertDirectoryReleasable(repo);
    }

    @Test
    void execute_interruptCancelsProcessAndDirectoryReleasableImmediately() throws Exception {
        Path repo = initRepo();
        GitCli cli = new GitCli(repo, TIMEOUT);
        AtomicReference<Thread> worker = new AtomicReference<>();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Throwable> future = pool.submit(() -> {
                worker.set(Thread.currentThread());
                try {
                    cli.execute(List.of("git", "hash-object", "--stdin"));
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });
            // 等待真实 git 子进程启动（hash-object --stdin 会一直阻塞等待 stdin EOF）
            awaitGitChildProcessStarted(worker);
            worker.get().interrupt();

            Throwable failure = future.get(15, TimeUnit.SECONDS);
            assertThat(failure).isInstanceOf(IllegalStateException.class);
            assertThat(failure.getMessage()).contains("中断");
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(15, TimeUnit.SECONDS);
        }

        // 取消后紧接着再次执行正常命令
        GitCli normal = new GitCli(repo, TIMEOUT);
        assertThat(normal.version()).contains("git version");
        assertThat(normal.statusPorcelain()).isBlank();

        // 测试目录立即可重命名并删除
        assertDirectoryReleasable(repo);
    }

    // ------------------------------------------------------------------
    // GitCommandException：命令摘要 + stderr 摘要（截断）
    // ------------------------------------------------------------------

    @Test
    void exception_carriesCommandSummaryAndTruncatesStderr() {
        String longStderr = "x".repeat(GitCommandException.MAX_STDERR_SUMMARY_CHARS * 3);
        GitCommandException failure = GitCommandException.nonZeroExit(List.of("git", "status"), 1, longStderr);

        assertThat(failure.getCommand()).containsExactly("git", "status");
        assertThat(failure.getExitCode()).isEqualTo(1);
        assertThat(failure.getStderrSummary())
                .startsWith("xxx")
                .endsWith("…（截断）");
        assertThat(failure.getMessage()).contains("exit=1").contains("[git, status]");

        GitCommandException timeout = GitCommandException.timedOut(List.of("git", "status"), TIMEOUT);
        assertThat(timeout.getExitCode()).isEqualTo(GitCommandException.EXIT_CODE_TIMED_OUT);
        assertThat(timeout.getMessage()).contains("超时");

        GitCommandException launch = GitCommandException.launchFailed(
                List.of("git", "status"), new IllegalStateException("git 不存在"));
        assertThat(launch.getExitCode()).isEqualTo(GitCommandException.EXIT_CODE_LAUNCH_FAILED);
    }

    // ------------------------------------------------------------------
    // 夹具：临时真实仓库（ProcessBuilder 参数数组直跑 git，仅测试初始化用）
    // ------------------------------------------------------------------

    /** git init + 本地配置（身份、gpgsign、autocrlf 只写仓库本地，不动全局）。 */
    private Path initRepo() {
        Path repo = tempDir.resolve("repo");
        try {
            Files.createDirectory(repo);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        runGit(repo, "init", "-b", "main");
        runGit(repo, "config", "user.name", FIXTURE_USER_NAME);
        runGit(repo, "config", "user.email", FIXTURE_USER_EMAIL);
        runGit(repo, "config", "commit.gpgsign", "false");
        runGit(repo, "config", "core.autocrlf", "false");
        // 关闭 fsmonitor：Windows 上后台守护进程会短暂持有 .git 目录/对象句柄，干扰句柄释放验证
        runGit(repo, "config", "core.fsmonitor", "false");
        return repo;
    }

    /** 夹具命令：以参数数组执行 git，非零退出码直接判失败。 */
    private static void runGit(Path dir, String... args) {
        List<String> command = new ArrayList<>(args.length + 1);
        command.add("git");
        command.addAll(Arrays.asList(args));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(dir.toFile());
        builder.environment().keySet().removeIf(name -> name.startsWith("GIT_"));
        try {
            Process process = builder.start();
            String stderr;
            try (InputStream errorStream = process.getErrorStream()) {
                stderr = new String(errorStream.readAllBytes(), StandardCharsets.UTF_8);
            }
            int exit = process.waitFor(30, TimeUnit.SECONDS) ? process.exitValue() : -1;
            if (exit != 0) {
                fail("夹具命令失败: " + command + "，exit=" + exit + "，stderr=" + stderr);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("夹具命令被中断: " + command);
        } catch (IOException e) {
            fail("夹具命令无法启动: " + command + "，原因: " + e.getMessage());
        }
    }

    /** 夹具查询命令：返回 stdout（去首尾空白）。 */
    private static String gitOut(Path dir, String... args) {
        List<String> command = new ArrayList<>(args.length + 1);
        command.add("git");
        command.addAll(Arrays.asList(args));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(dir.toFile());
        builder.environment().keySet().removeIf(name -> name.startsWith("GIT_"));
        try {
            Process process = builder.start();
            String stdout;
            try (InputStream in = process.getInputStream()) {
                stdout = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            int exit = process.waitFor(30, TimeUnit.SECONDS) ? process.exitValue() : -1;
            if (exit != 0) {
                fail("夹具查询失败: " + command + "，exit=" + exit);
            }
            return stdout.strip();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail("夹具查询被中断: " + command);
        } catch (IOException e) {
            return fail("夹具查询无法启动: " + command + "，原因: " + e.getMessage());
        }
    }

    /** 写入仓库内文本文件（父目录为仓库根）。 */
    private static void write(Path repo, String name, String content) {
        try {
            Files.writeString(repo.resolve(name), content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 等待执行线程启动并出现 git 子进程（用于中断/取消用例确保进程确实已启动）。 */
    private static void awaitGitChildProcessStarted(AtomicReference<Thread> worker) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (worker.get() != null && ProcessHandle.current().children().findAny().isPresent()) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("等待 git 子进程启动时被中断");
            }
        }
        fail("等待 git 子进程启动超时");
    }

    /** 断言目录可立即重命名并递归删除（验证无残留进程/管道句柄占用，尤其 Windows）。 */
    private static void assertDirectoryReleasable(Path repo) {
        Path moved = repo.resolveSibling(repo.getFileName() + "-moved");
        try {
            Files.move(repo, moved);
        } catch (IOException e) {
            throw new UncheckedIOException("测试目录仍被占用，无法重命名: " + repo, e);
        }
        assertThat(moved).isDirectory();
        try {
            deleteRecursively(moved);
        } catch (IOException e) {
            throw new UncheckedIOException("测试目录无法删除: " + moved, e);
        }
        assertThat(moved).doesNotExist();
    }

    private static void deleteRecursively(Path dir) throws IOException {
        List<Path> sorted;
        try (var paths = Files.walk(dir)) {
            sorted = new ArrayList<>(paths.toList());
        }
        sorted.sort(Comparator.reverseOrder());
        // Windows 上进程退出后句柄回收可能有极短延迟：有限重试，超时仍失败则暴露真实占用
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        for (Path path : sorted) {
            IOException last = null;
            while (true) {
                try {
                    // Git 松散对象在 Windows 上可能带只读属性，Files.delete 会报 AccessDenied，先清除
                    try {
                        Files.setAttribute(path, "dos:readonly", false);
                    } catch (IOException | UnsupportedOperationException ignored) {
                        // 目录或非 Windows 文件系统可能不支持该属性，忽略后继续尝试删除
                    }
                    Files.deleteIfExists(path);
                    last = null;
                    break;
                } catch (IOException e) {
                    last = e;
                    if (System.nanoTime() >= deadline) {
                        throw e;
                    }
                    try {
                        Thread.sleep(25);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
            if (last != null) {
                throw last;
            }
        }
    }
}
