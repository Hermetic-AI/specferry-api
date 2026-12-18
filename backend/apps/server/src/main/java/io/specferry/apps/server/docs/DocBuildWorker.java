package io.specferry.apps.server.docs;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.specferry.adapters.mysql.JdbcDocStore;
import io.specferry.apps.server.SpecFerryProperties;
import io.specferry.apps.server.metrics.SpecFerryMetrics;
import io.specferry.core.model.CanonicalJson;
import io.specferry.core.model.IrObject;
import io.specferry.core.model.ObjectDigest;
import io.specferry.core.model.ObjectId;
import io.specferry.core.model.Sha256Digest;
import io.specferry.core.model.doc.DocRelease;
import io.specferry.core.model.doc.DocReleaseState;
import io.specferry.core.model.doc.DocSite;
import io.specferry.core.model.doc.DocStore;
import io.specferry.core.model.revision.LineHead;
import io.specferry.core.model.revision.RevisionStore;
import io.specferry.core.model.revision.StoredObject;
import io.specferry.tooling.docs.DocView;
import io.specferry.tooling.docs.DocViewBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

/**
 * 文档发布构建 worker（docs/03 §4.2「发布事务」的构建段）。
 *
 * <p>每次轮询单条认领（{@link DocStore#claimNext(String, long, int)}，SKIP LOCKED 多实例安全，
 * 同站点已有 BUILDING 时跳过以保证同站点保序、跨站点并行）。构建采用暂存目录：
 * 先写入 {@code {dataDir}/tmp/{releaseId}/{attempt}/{artifactId}/} 的 doc.json、index.html、manifest.json 并
 * 校验，再整体移动到 {@code {dataDir}/releases/{releaseId}/build-{artifactId}/}；失败只清理本次暂存目录。
 *
 * <p>构建前校验来源版本根摘要仍等于发布固定的 {@code sourceRootHash}，加载对象后按参与对象
 * 重算根摘要再次比对；任何不一致、超时或异常都回填 FAILED（携带截断摘要，不中断调度），
 * 站点保持原发布不变。成功回填带 workerId/attempt 所有权校验；若站点已被更新发布或回滚取代，
 * 发布保持 READY 并记录未上线原因，不切换当前发布。
 *
 * <p>{@code DocStore} 缺席时（免库启动测试等上下文）跳过轮询——{@link ObjectProvider} 模式。
 */
@Component
public class DocBuildWorker {

    private static final Logger log = LoggerFactory.getLogger(DocBuildWorker.class);

    /** error 列宽（VARCHAR(255)），超长摘要截断。 */
    static final int ERROR_SUMMARY_MAX_LENGTH = 255;

    /** 单个发布允许的最大参与对象数（背压/限额，防超大版本拖垮构建）。 */
    static final int DEFAULT_MAX_OBJECTS = 10000;

    /** 单个发布允许的最大产物字节数（doc.json + index.html，默认 10 MiB）。 */
    static final long DEFAULT_MAX_ARTIFACT_BYTES = 10L * 1024 * 1024;

    private final ObjectProvider<DocStore> docStores;
    private final ObjectProvider<RevisionStore> revisionStores;
    private final SpecFerryProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    /** 单个发布最大构建尝试次数（超过后由回收逻辑标记 FAILED）。 */
    @Value("${specferry.docs.max-build-attempts:3}")
    private int maxBuildAttempts = 3;

    /** 单次认领的构建租约时长（秒），过期后其他 worker 可回收重试。 */
    @Value("${specferry.docs.lease-seconds:${specferry.docs.build-lease-seconds:60}}")
    private long leaseSeconds = 60;

    /** 单次构建超时（秒），在渲染与写入阶段检查，超时按失败回填。 */
    @Value("${specferry.docs.build-timeout-seconds:60}")
    private long buildTimeoutSeconds = 60;

    /** 单次发布最大参与对象数（背压/限额），超过按失败回填并退避。 */
    @Value("${specferry.docs.max-objects:10000}")
    private int maxObjects = DEFAULT_MAX_OBJECTS;

    /** 单次发布最大产物字节数（doc.json + index.html，默认 10 MiB），超过按失败回填。 */
    @Value("${specferry.docs.max-artifact-bytes:10485760}")
    private long maxArtifactBytes = DEFAULT_MAX_ARTIFACT_BYTES;

    /**
     * 单实例并发度（默认 1）：调度轮询时并行执行 N 次 {@link #pollOnce()}，同站点已有 BUILDING
     * 时由存储跳过以保证同站点保序，跨站点可并行构建；多实例同样经 SKIP LOCKED 并行。
     */
    @Value("${specferry.docs.worker-concurrency:1}")
    private int workerConcurrency = 1;

    /** 按需创建的有界构建线程池（仅 workerConcurrency > 1 时使用）。 */
    private ExecutorService buildPool;

    /** 本实例 worker 标识（用于 BUILDING 所有权校验）。 */
    private final String instanceWorkerId = "doc-worker-" + UUID.randomUUID();

    /** 生产构造：系统 UTC 时钟（多构造时显式标注装配入口）。 */
    @Autowired
    public DocBuildWorker(ObjectProvider<DocStore> docStores, ObjectProvider<RevisionStore> revisionStores,
            SpecFerryProperties properties, ObjectMapper objectMapper) {
        this(docStores, revisionStores, properties, objectMapper, Clock.systemUTC(), 3, 60, 60);
    }

    /** 测试/离线复现用：注入固定时钟保证渲染确定性。 */
    DocBuildWorker(ObjectProvider<DocStore> docStores, ObjectProvider<RevisionStore> revisionStores,
            SpecFerryProperties properties, ObjectMapper objectMapper, Clock clock) {
        this(docStores, revisionStores, properties, objectMapper, clock, 3, 60, 60);
    }

    /** 测试用：显式指定尝试上限、租约与构建超时（限额取默认值）。 */
    DocBuildWorker(ObjectProvider<DocStore> docStores, ObjectProvider<RevisionStore> revisionStores,
            SpecFerryProperties properties, ObjectMapper objectMapper, Clock clock,
            int maxBuildAttempts, long leaseSeconds, long buildTimeoutSeconds) {
        this(docStores, revisionStores, properties, objectMapper, clock,
                maxBuildAttempts, leaseSeconds, buildTimeoutSeconds,
                DEFAULT_MAX_OBJECTS, DEFAULT_MAX_ARTIFACT_BYTES);
    }

    /** 测试用：显式指定尝试上限、租约、构建超时与背压限额（对象数/产物字节）。 */
    DocBuildWorker(ObjectProvider<DocStore> docStores, ObjectProvider<RevisionStore> revisionStores,
            SpecFerryProperties properties, ObjectMapper objectMapper, Clock clock,
            int maxBuildAttempts, long leaseSeconds, long buildTimeoutSeconds,
            int maxObjects, long maxArtifactBytes) {
        this.docStores = docStores;
        this.revisionStores = revisionStores;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.maxBuildAttempts = maxBuildAttempts;
        this.leaseSeconds = leaseSeconds;
        this.buildTimeoutSeconds = buildTimeoutSeconds;
        this.maxObjects = maxObjects;
        this.maxArtifactBytes = maxArtifactBytes;
    }

    /**
     * 调度开关：默认开启；集成测试经 {@code specferry.docs.scheduler-enabled=false} 或
     * {@link #setSchedulerEnabled(boolean)} 关闭后台轮询，改用显式 {@link #pollOnce()} 保证断言确定性。
     */
    @Value("${specferry.docs.scheduler-enabled:true}")
    private volatile boolean schedulerEnabled = true;

    /** 仅供测试控制调度轮询；生产默认开启。 */
    public void setSchedulerEnabled(boolean enabled) {
        this.schedulerEnabled = enabled;
    }

    /** 调度入口：按 {@code specferry.docs.build-poll-delay-ms}（默认 2000ms）固定延迟轮询。 */
    @Scheduled(fixedDelayString = "${specferry.docs.build-poll-delay-ms:2000}")
    public void poll() {
        if (!schedulerEnabled) {
            return;
        }
        int concurrency = Math.max(1, workerConcurrency);
        if (concurrency == 1) {
            pollOnce();
            return;
        }
        // 并行执行 N 次独立认领：claimNext 使用 SKIP LOCKED + 同站点 BUILDING 守卫，保证不重复认领与同站点保序
        List<Callable<Integer>> tasks = new ArrayList<>(concurrency);
        for (int i = 0; i < concurrency; i++) {
            tasks.add(this::pollOnce);
        }
        try {
            List<Future<Integer>> futures = pool().invokeAll(tasks);
            for (Future<Integer> future : futures) {
                future.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            log.warn("并发发布轮询子任务失败（已由单次构建异常回填处理）: {}", e.getCause() == null
                    ? e.getMessage() : e.getCause().getMessage());
        }
    }

    private synchronized ExecutorService pool() {
        if (buildPool == null) {
            buildPool = Executors.newFixedThreadPool(Math.max(1, workerConcurrency), runnable -> {
                Thread thread = new Thread(runnable, "doc-build-worker");
                thread.setDaemon(true);
                return thread;
            });
        }
        return buildPool;
    }

    @PreDestroy
    void shutdownPool() {
        ExecutorService pool = buildPool;
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    /**
     * 单次轮询：认领一条 QUEUED 发布并同步构建；无可认领行或 DocStore 未装配时不做事。
     *
     * @return 本次构建的发布条数（0 或 1）
     */
    public int pollOnce() {
        DocStore store = docStores.getIfAvailable();
        if (store == null) {
            return 0;
        }
        // 将 worker 的尝试上限同步给真实 JDBC 存储；测试替身不受影响
        if (store instanceof JdbcDocStore jdbcStore) {
            jdbcStore.setMaxBuildAttempts(maxBuildAttempts);
        }
        // 认领一条发布：JdbcDocStore 内部按同一 max-build-attempts 配置回收超限任务
        Optional<DocRelease> claimed = store.claimNext("doc-worker-" + UUID.randomUUID(), leaseSeconds);
        if (claimed == null || claimed.isEmpty()) {
            return 0;
        }
        buildRelease(store, claimed.get());
        return 1;
    }

    /** 构建单条发布；任何异常回填 FAILED，不向调度器传播。 */
    private void buildRelease(DocStore store, DocRelease release) {
        String claimWorker = release.workerId() == null || release.workerId().isBlank()
                ? instanceWorkerId : release.workerId();
        int attempt = release.buildAttempt() > 0 ? release.buildAttempt() : 1;
        ObjectId artifactId = ObjectId.newId();
        Path stagingDir = DocReleaseLayout.stagingDirectory(properties.dataDir(), release.releaseId(), attempt)
                .resolve(artifactId.value());
        Instant startedAt = clock.instant();
        long startNanos = System.nanoTime();
        boolean success = false;
        try {
            DocRelease finished = doBuild(store, release, claimWorker, attempt, stagingDir, startedAt, artifactId);
            success = true;
            if (finished != null && finished.notDeployedReason() != null) {
                log.info("文档发布构建成功但未上线（READY）：releaseId={}, rev={}, siteId={}, reason={}",
                        release.releaseId().value(), release.rev(), release.siteId().value(),
                        finished.notDeployedReason());
            } else {
                log.info("文档发布构建成功并已上线：releaseId={}, rev={}, siteId={}, attempt={}",
                        release.releaseId().value(), release.rev(), release.siteId().value(), attempt);
            }
        } catch (Exception e) {
            cleanupStaging(stagingDir);
            log.error("文档发布构建失败：releaseId={}, rev={}, attempt={}",
                    release.releaseId().value(), release.rev(), attempt, e);
            failBuild(store, release.releaseId(), claimWorker, attempt, e);
        } finally {
            long durationMillis = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            SpecFerryMetrics.recordDocBuild(durationMillis, success);
        }
    }

    /** 构建主体：校验来源 → 读对象 → 渲染 → 写暂存 → 清单 → 原子移动 → 登记资源 → READY。 */
    private DocRelease doBuild(DocStore store, DocRelease release, String claimWorker, int attempt,
            Path stagingDir, Instant startedAt, ObjectId artifactId) throws IOException {
        RevisionStore revisionStore = revisionStores.getIfAvailable();
        if (revisionStore == null) {
            throw new IllegalStateException("RevisionStore 未装配（需要 MySQL 适配器提供 JdbcTemplate）");
        }
        checkTimeout(startedAt);

        // 构建前校验来源版本根摘要仍与入队时固定的一致（来源版本不可变）
        if (release.sourceRootHash() != null) {
            Optional<Sha256Digest> currentRoot =
                    revisionStore.rootAtRevision(release.projectId(), release.lineId(), release.rev());
            Sha256Digest actual = currentRoot.orElse(null);
            if (actual == null) {
                Optional<LineHead> head = revisionStore.head(release.projectId(), release.lineId());
                if (head.isPresent() && head.get().rev() == release.rev()) {
                    // 当前水位版本可由 head 提供根摘要
                    actual = head.get().rootHash();
                }
                if (actual == null && release.rev() == 0
                        && ObjectDigest.emptyRoot().equals(release.sourceRootHash())) {
                    // 空线 rev=0：历史版本根摘要即空根
                    actual = ObjectDigest.emptyRoot();
                }
            }
            if (actual == null || !actual.equals(release.sourceRootHash())) {
                throw new IllegalStateException("发布来源版本根摘要不匹配，拒绝构建: rev=" + release.rev());
            }
        }

        // 站点标题缺省回落 slug（docs/03 §4.1：settings.title 优先）
        Optional<DocSite> site = store.findSite(release.siteId());
        String siteTitle = site == null ? release.siteId().value()
                : site.map(DocSite::slug).orElse(release.siteId().value());
        List<StoredObject> objects =
                revisionStore.loadAtRevision(release.projectId(), release.lineId(), release.rev());
        checkTimeout(startedAt);
        // 背压/限额：参与对象数超过上限直接失败回填，避免超大版本拖垮构建
        if (objects.size() > maxObjects) {
            throw new IllegalStateException(
                    "对象数量超过发布上限: " + objects.size() + " > " + maxObjects);
        }

        // 构建后按参与对象重算根摘要再校验，防止读到不一致的对象集
        if (release.sourceRootHash() != null) {
            Sha256Digest recomputed = recomputeRoot(objects);
            if (!recomputed.equals(release.sourceRootHash())) {
                throw new IllegalStateException("按参与对象重算的根摘要与发布来源不一致: rev=" + release.rev());
            }
        }

        DocView view = new DocViewBuilder(clock).render(objects, release.rev(), siteTitle);
        byte[] docJsonBytes = serialize(view);
        byte[] indexHtmlBytes = new DocViewBuilder(clock).renderIndexHtml(view)
                .getBytes(StandardCharsets.UTF_8);
        // 背压/限额：写暂存前校验产物字节数（单文件与合计均不得超过上限）
        checkArtifactBytes(docJsonBytes.length, indexHtmlBytes.length);
        Files.createDirectories(stagingDir.getParent());
        Files.createDirectory(stagingDir);
        Files.write(stagingDir.resolve(DocReleaseLayout.FILE_DOC_JSON), docJsonBytes);
        checkTimeout(startedAt);
        Files.write(stagingDir.resolve(DocReleaseLayout.FILE_INDEX_HTML), indexHtmlBytes);
        checkTimeout(startedAt);

        byte[] manifestBytes = writeManifest(stagingDir);
        Sha256Digest manifestHash = Sha256Digest.of(manifestBytes);
        checkTimeout(startedAt);

        // 校验暂存产物完整后再整体移动到最终目录
        verifyStagingArtifacts(stagingDir, manifestBytes);
        // 发布前再次核对执行权：租约过期被接管后旧执行者不得覆盖新产物
        Optional<DocRelease> latest = store.findRelease(release.releaseId());
        if (latest != null && latest.isPresent()) {
            DocRelease current = latest.get();
            boolean workerMismatch = current.workerId() != null && !claimWorker.equals(current.workerId());
            boolean attemptMismatch = current.buildAttempt() > 0 && current.buildAttempt() != attempt;
            if (current.state() != DocReleaseState.BUILDING || workerMismatch || attemptMismatch) {
                throw new IllegalStateException("发布执行权已失效，放弃写入产物: releaseId=" + release.releaseId().value());
            }
        }
        Path releaseDir = DocReleaseLayout.artifactDirectory(properties.dataDir(), release.releaseId(), artifactId);
        publishStaging(stagingDir, releaseDir);
        cleanupStaging(stagingDir);
        checkTimeout(startedAt);

        return store.publishBuild(release.releaseId(), manifestHash, claimWorker, attempt, artifactId, objects);
    }

    /** 按参与对象重算根摘要（与版本存储写入口径一致：ObjectDigest.full + ObjectDigest.root）。 */
    private static Sha256Digest recomputeRoot(List<StoredObject> objects) {
        Map<ObjectId, Sha256Digest> active = new HashMap<>();
        for (StoredObject object : objects) {
            active.put(object.id(), ObjectDigest.full(IrObject.of(
                    object.kind(), object.id(), object.parentId(), object.orderKey(), object.payload())));
        }
        return ObjectDigest.root(active);
    }

    /** 产物字节限额检查：单文件或 doc.json + index.html 合计超过上限即失败。 */
    private void checkArtifactBytes(long docJsonBytes, long indexHtmlBytes) {
        long total = docJsonBytes + indexHtmlBytes;
        if (docJsonBytes > maxArtifactBytes || indexHtmlBytes > maxArtifactBytes
                || total > maxArtifactBytes) {
            throw new IllegalStateException("发布产物字节数超过上限: total=" + total
                    + " (doc.json=" + docJsonBytes + ", index.html=" + indexHtmlBytes
                    + "), max=" + maxArtifactBytes);
        }
    }

    /** 构建超时检查：在渲染、写入、移动与回填前调用，超时抛异常按失败回填。 */
    private void checkTimeout(Instant startedAt) {
        if (buildTimeoutSeconds < 0) {
            return;
        }
        long elapsedMillis = Duration.between(startedAt, clock.instant()).toMillis();
        if (elapsedMillis >= buildTimeoutSeconds * 1000L) {
            throw new IllegalStateException("文档发布构建超时（超过 " + buildTimeoutSeconds + " 秒）");
        }
    }

    /** 失败回填：异常摘要截断到 error 列宽；回填本身失败只记日志（不中断调度）。 */
    private void failBuild(DocStore store, ObjectId releaseId, String workerId, int attempt, Exception failure) {
        String message = failure.getMessage() == null ? "" : failure.getMessage();
        String summary = failure.getClass().getSimpleName() + ": " + message;
        if (summary.length() > ERROR_SUMMARY_MAX_LENGTH) {
            summary = summary.substring(0, ERROR_SUMMARY_MAX_LENGTH);
        }
        try {
            store.finishBuild(releaseId, null, false, summary, workerId, attempt);
        } catch (Exception e) {
            log.error("构建失败状态回填异常：releaseId={}, attempt={}", releaseId.value(), attempt, e);
        }
    }

    private byte[] serialize(DocView view) {
        try {
            return objectMapper.writeValueAsBytes(view);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("DocView 序列化失败", e);
        }
    }

    /**
     * 生成并写入 manifest.json：目录内产物文件按路径排序，逐文件 SHA-256，输出 canonical JSON
     * 字节；返回值即 manifest.json 的字节，其 SHA-256 就是 {@code manifestHash}（docs/03 §4.2）。
     * 显式排除 manifest.json 自身，避免清单自引用。
     */
    static byte[] writeManifest(Path releaseDir) throws IOException {
        List<String> paths;
        try (Stream<Path> entries = Files.list(releaseDir)) {
            paths = entries.filter(Files::isRegularFile)
                    .map(path -> releaseDir.relativize(path).toString().replace('\\', '/'))
                    .filter(path -> !DocReleaseLayout.FILE_MANIFEST_JSON.equals(path))
                    .sorted(Comparator.naturalOrder())
                    .toList();
        }
        ArrayNode manifest = new ArrayNode(JsonNodeFactory.instance);
        for (String path : paths) {
            byte[] content = Files.readAllBytes(releaseDir.resolve(path));
            ObjectNode entry = manifest.addObject();
            entry.put("path", path);
            entry.put("sha256", Sha256Digest.of(content).toHex());
        }
        byte[] bytes = CanonicalJson.canonicalize(manifest);
        Files.write(releaseDir.resolve(DocReleaseLayout.FILE_MANIFEST_JSON), bytes);
        return bytes;
    }

    /** 校验暂存目录内关键产物与 manifest 条目一致（写完后、移动前）。 */
    private static void verifyStagingArtifacts(Path stagingDir, byte[] manifestBytes) throws IOException {
        com.fasterxml.jackson.databind.JsonNode manifest =
                new ObjectMapper().readTree(manifestBytes);
        if (manifest == null || !manifest.isArray()) {
            throw new IllegalStateException("manifest.json 不是数组");
        }
        Map<String, String> entries = new HashMap<>();
        for (com.fasterxml.jackson.databind.JsonNode entry : manifest) {
            if (!entry.isObject() || !entry.path("path").isTextual() || !entry.path("sha256").isTextual()) {
                throw new IllegalStateException("manifest.json 条目格式非法");
            }
            entries.put(entry.get("path").textValue(), entry.get("sha256").textValue());
        }
        for (String required : List.of(DocReleaseLayout.FILE_DOC_JSON, DocReleaseLayout.FILE_INDEX_HTML)) {
            String expected = entries.get(required);
            if (expected == null) {
                throw new IllegalStateException("manifest.json 缺少关键产物: " + required);
            }
            byte[] content = Files.readAllBytes(stagingDir.resolve(required));
            if (!Sha256Digest.of(content).toHex().equalsIgnoreCase(expected)) {
                throw new IllegalStateException("暂存产物摘要与清单不一致: " + required);
            }
        }
    }

    /** 目录只写一次。跨盘复制时即使部分文件可见，读取端也没有指向该目录的已提交记录。 */
    static void publishStaging(Path stagingDir, Path releaseDir) throws IOException {
        Files.createDirectories(releaseDir.getParent());
        try {
            Files.move(stagingDir, releaseDir, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.createDirectory(releaseDir);
            try (Stream<Path> files = Files.list(stagingDir)) {
                for (Path file : files.toList()) {
                    Files.copy(file, releaseDir.resolve(file.getFileName()));
                }
            }
        }
    }

    /** 只清理终态发布中未获选的独立目录。构建中和数据库状态未知时保留文件。 */
    @Scheduled(fixedDelayString = "${specferry.docs.cleanup-delay-ms:3600000}")
    public void cleanupOrphans() {
        if (!schedulerEnabled) {
            return;
        }
        DocStore store = docStores.getIfAvailable();
        Path releases = Path.of(properties.dataDir(), DocReleaseLayout.RELEASES_DIR);
        if (store == null || !Files.isDirectory(releases)) {
            return;
        }
        try (Stream<Path> dirs = Files.list(releases)) {
            for (Path dir : dirs.filter(path -> Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)).toList()) {
                String releaseName = dir.getFileName().toString();
                if (!ObjectId.isCanonical(releaseName)) {
                    continue;
                }
                // 先枚举候选，再核对数据库，防止 FAILED 重新入队后误删新尝试。
                List<Path> candidates;
                try (Stream<Path> files = Files.list(dir)) {
                    candidates = files.filter(file -> {
                        String name = file.getFileName().toString();
                        return name.startsWith("build-") && ObjectId.isCanonical(name.substring(6))
                                && Files.isDirectory(file, java.nio.file.LinkOption.NOFOLLOW_LINKS);
                    }).toList();
                }
                if (candidates.isEmpty()) {
                    continue;
                }
                DocRelease release = store.findRelease(ObjectId.of(releaseName)).orElse(null);
                if (release == null || (release.state() != DocReleaseState.READY
                        && release.state() != DocReleaseState.FAILED)) {
                    continue;
                }
                for (Path candidate : candidates) {
                    if (release.artifactId() == null
                            || !candidate.getFileName().toString().equals("build-" + release.artifactId().value())) {
                        deleteRecursively(candidate);
                    }
                }
            }
        } catch (IOException e) {
            log.warn("清理未使用的文档产物失败", e);
        }
    }

    /** 清理本次暂存目录（不触碰其他尝试与其他发布）；失败只记日志。 */
    private static void cleanupStaging(Path stagingDir) {
        try {
            if (Files.exists(stagingDir)) {
                deleteRecursively(stagingDir);
            }
            Path releaseTmpDir = stagingDir.getParent();
            if (releaseTmpDir != null && Files.isDirectory(releaseTmpDir)) {
                try (Stream<Path> remaining = Files.list(releaseTmpDir)) {
                    if (remaining.findAny().isEmpty()) {
                        Files.deleteIfExists(releaseTmpDir);
                    }
                }
            }
        } catch (IOException e) {
            log.warn("清理构建暂存目录失败：{}", stagingDir, e);
        }
    }

    private static void deleteRecursively(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
