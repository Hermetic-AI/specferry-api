package io.specferry.apps.server.metrics;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 业务指标（P2-03）：通过 Micrometer 暴露 outbox 积压、文档发布队列与版本提交/冲突等运行指标。
 *
 * <p>数据库类指标以 Gauge 形式注册，抓取时实时查询数据库；查询失败（数据库暂不可达、表尚未迁移）
 * 记录失败次数并返回 NaN，避免单个指标故障拖垮 {@code /actuator/metrics}。无数据源（如不接库的
 * 上下文测试）时安全跳过数据库指标；无 {@link MeterRegistry} 时全部跳过。
 *
 * <p>版本提交/冲突与导入阻断损失用进程内 {@link AtomicLong} 计数（{@code FunctionCounter} 暴露），
 * 供服务层以静态方法轻量递增，不引入额外依赖注入。单实例部署口径；多实例时各实例分别计数。
 */
@Component
public class SpecFerryMetrics {

    private static final Logger log = LoggerFactory.getLogger(SpecFerryMetrics.class);

    /** outbox 待投递（含租约中）事件数。 */
    public static final String OUTBOX_BACKLOG = "specferry.outbox.backlog";
    /** outbox 终态失败事件数。 */
    public static final String OUTBOX_FAILED = "specferry.outbox.failed";
    /** 文档发布各状态数量。 */
    public static final String DOCS_QUEUED = "specferry.docs.queued";
    public static final String DOCS_BUILDING = "specferry.docs.building";
    public static final String DOCS_READY = "specferry.docs.ready";
    public static final String DOCS_FAILED = "specferry.docs.failed";
    /** 最老 QUEUED 发布已等待秒数（无排队为 0）。 */
    public static final String DOCS_OLDEST_QUEUED_AGE_SECONDS = "specferry.docs.oldest_queued_age_seconds";
    /** 租约已过期的 BUILDING 发布数（疑似 worker 崩溃或卡死）。 */
    public static final String DOCS_OVERDUE_BUILDING = "specferry.docs.overdue_building";
    /** 文档发布构建总次数、失败次数与累计耗时（秒）。 */
    public static final String DOCS_BUILDS_TOTAL = "specferry.docs.builds.total";
    public static final String DOCS_BUILDS_FAILED = "specferry.docs.builds.failed";
    public static final String DOCS_BUILD_DURATION_SECONDS_TOTAL =
            "specferry.docs.build.duration_seconds_total";
    /** 版本提交成功数、版本冲突数、被阻断的导入损失条数。 */
    public static final String REVISIONS_COMMITTED = "specferry.revisions.committed";
    public static final String REVISIONS_CONFLICTS = "specferry.revisions.conflicts";
    public static final String IMPORTS_LOSSES_BLOCKED = "specferry.imports.losses.blocked";

    static final String SQL_OUTBOX_BACKLOG =
            "SELECT COUNT(*) FROM outbox WHERE state IN ('PENDING','LEASED')";
    static final String SQL_OUTBOX_FAILED = "SELECT COUNT(*) FROM outbox WHERE state = 'FAILED'";
    static final String SQL_DOC_STATE_COUNT = "SELECT COUNT(*) FROM doc_release WHERE state = ?";
    static final String SQL_DOC_OLDEST_QUEUED_AGE =
            "SELECT COALESCE(TIMESTAMPDIFF(SECOND, MIN(created_at), UTC_TIMESTAMP(6)), 0)"
                    + " FROM doc_release WHERE state = 'QUEUED'";
    static final String SQL_DOC_OVERDUE_BUILDING =
            "SELECT COUNT(*) FROM doc_release WHERE state = 'BUILDING'"
                    + " AND (lease_until IS NULL OR lease_until < UTC_TIMESTAMP(6))";

    private static final String STATE_QUEUED = "QUEUED";
    private static final String STATE_BUILDING = "BUILDING";
    private static final String STATE_READY = "READY";
    private static final String STATE_FAILED = "FAILED";

    private static final AtomicLong REVISIONS_COMMITTED_COUNTER = new AtomicLong();
    private static final AtomicLong REVISIONS_CONFLICTS_COUNTER = new AtomicLong();
    private static final AtomicLong IMPORTS_LOSSES_BLOCKED_COUNTER = new AtomicLong();
    private static final AtomicLong DOC_BUILDS_TOTAL_COUNTER = new AtomicLong();
    private static final AtomicLong DOC_BUILDS_FAILED_COUNTER = new AtomicLong();
    private static final AtomicLong DOC_BUILD_DURATION_MILLIS_COUNTER = new AtomicLong();

    public SpecFerryMetrics(ObjectProvider<MeterRegistry> meterRegistryProvider,
            ObjectProvider<JdbcTemplate> jdbcTemplateProvider) {
        MeterRegistry registry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
        if (registry == null) {
            return;
        }
        registerCounters(registry);
        JdbcTemplate jdbc = jdbcTemplateProvider == null ? null : jdbcTemplateProvider.getIfAvailable();
        if (jdbc == null) {
            // 无数据源上下文（如不接库的启动测试）：只保留进程内计数器，跳过数据库指标
            return;
        }
        registerDbGauges(registry, jdbc);
    }

    /** 记录一次版本提交成功（非重放）。 */
    public static void recordRevisionCommitted() {
        REVISIONS_COMMITTED_COUNTER.incrementAndGet();
    }

    /** 记录一次版本冲突（水位过期、摘要不匹配、幂等键冲突）。 */
    public static void recordRevisionConflict() {
        REVISIONS_CONFLICTS_COUNTER.incrementAndGet();
    }

    /** 记录被阻断的导入损失条数。 */
    public static void recordImportLossesBlocked(int count) {
        if (count > 0) {
            IMPORTS_LOSSES_BLOCKED_COUNTER.addAndGet(count);
        }
    }

    public static long revisionsCommitted() {
        return REVISIONS_COMMITTED_COUNTER.get();
    }

    public static long revisionsConflicts() {
        return REVISIONS_CONFLICTS_COUNTER.get();
    }

    public static long importsLossesBlocked() {
        return IMPORTS_LOSSES_BLOCKED_COUNTER.get();
    }

    /**
     * 记录一次文档发布构建（成功与失败均计入总次数与耗时；失败额外计入失败计数）。
     * 无 {@link MeterRegistry} 时仅更新静态计数，无副作用、不抛异常。
     *
     * @param durationMillis 本次构建耗时（毫秒，负数按 0 处理）
     * @param success        是否构建成功
     */
    public static void recordDocBuild(long durationMillis, boolean success) {
        DOC_BUILDS_TOTAL_COUNTER.incrementAndGet();
        if (!success) {
            DOC_BUILDS_FAILED_COUNTER.incrementAndGet();
        }
        if (durationMillis > 0) {
            DOC_BUILD_DURATION_MILLIS_COUNTER.addAndGet(durationMillis);
        }
    }

    public static long docBuildsTotal() {
        return DOC_BUILDS_TOTAL_COUNTER.get();
    }

    public static long docBuildsFailed() {
        return DOC_BUILDS_FAILED_COUNTER.get();
    }

    public static double docBuildDurationSeconds() {
        return DOC_BUILD_DURATION_MILLIS_COUNTER.get() / 1000.0;
    }

    private static void registerCounters(MeterRegistry registry) {
        FunctionCounter.builder(REVISIONS_COMMITTED, REVISIONS_COMMITTED_COUNTER, AtomicLong::get)
                .description("成功提交的版本数（不含幂等重放）")
                .register(registry);
        FunctionCounter.builder(REVISIONS_CONFLICTS, REVISIONS_CONFLICTS_COUNTER, AtomicLong::get)
                .description("版本提交冲突次数")
                .register(registry);
        FunctionCounter.builder(IMPORTS_LOSSES_BLOCKED, IMPORTS_LOSSES_BLOCKED_COUNTER, AtomicLong::get)
                .description("被阻断的 OpenAPI 导入损失条数")
                .register(registry);
        FunctionCounter.builder(DOCS_BUILDS_TOTAL, DOC_BUILDS_TOTAL_COUNTER, AtomicLong::get)
                .description("文档发布构建总次数（成功 + 失败）")
                .register(registry);
        FunctionCounter.builder(DOCS_BUILDS_FAILED, DOC_BUILDS_FAILED_COUNTER, AtomicLong::get)
                .description("文档发布构建失败次数")
                .register(registry);
        FunctionCounter.builder(DOCS_BUILD_DURATION_SECONDS_TOTAL, DOC_BUILD_DURATION_MILLIS_COUNTER,
                        counter -> counter.get() / 1000.0)
                .description("文档发布构建累计耗时（秒）")
                .baseUnit("seconds")
                .register(registry);
    }

    public static final String COLLECTION_FAILURES = "specferry.collection.failures";
    public static final String LAST_SUCCESS = "specferry.collection.last.success.seconds";

    private static void registerDbGauges(MeterRegistry registry, JdbcTemplate jdbc) {
        registerQuery(registry, OUTBOX_BACKLOG, "outbox 待投递事件数（PENDING + LEASED）",
                () -> jdbc.queryForObject(SQL_OUTBOX_BACKLOG, Long.class));
        registerQuery(registry, OUTBOX_FAILED, "outbox 终态失败事件数（FAILED）",
                () -> jdbc.queryForObject(SQL_OUTBOX_FAILED, Long.class));
        registerDocStateGauge(registry, jdbc, DOCS_QUEUED, STATE_QUEUED);
        registerDocStateGauge(registry, jdbc, DOCS_BUILDING, STATE_BUILDING);
        registerDocStateGauge(registry, jdbc, DOCS_READY, STATE_READY);
        registerDocStateGauge(registry, jdbc, DOCS_FAILED, STATE_FAILED);
        registerQuery(registry, DOCS_OLDEST_QUEUED_AGE_SECONDS, "最老 QUEUED 发布已等待秒数",
                () -> jdbc.queryForObject(SQL_DOC_OLDEST_QUEUED_AGE, Long.class));
        registerQuery(registry, DOCS_OVERDUE_BUILDING, "租约已过期的 BUILDING 发布数",
                () -> jdbc.queryForObject(SQL_DOC_OVERDUE_BUILDING, Long.class));
    }

    private static void registerDocStateGauge(MeterRegistry registry, JdbcTemplate jdbc, String metricName,
            String state) {
        registerQuery(registry, metricName, "文档发布状态为 " + state + " 的数量",
                () -> jdbc.queryForObject(SQL_DOC_STATE_COUNT, Long.class, state));
    }

    private static void registerQuery(MeterRegistry registry, String metric, String description,
            java.util.function.Supplier<Long> query) {
        var failures = registry.counter(COLLECTION_FAILURES, "metric", metric);
        AtomicLong lastSuccess = new AtomicLong();
        Gauge.builder(LAST_SUCCESS, lastSuccess, AtomicLong::get).tag("metric", metric)
                .description("上次成功采集的 Unix 时间戳，0 表示尚未成功").register(registry);
        Gauge.builder(metric, query, supplier -> {
            try {
                long value = supplier.get();
                lastSuccess.set(java.time.Instant.now().getEpochSecond());
                return value;
            } catch (RuntimeException e) {
                failures.increment();
                log.debug("采集指标失败 metric={}", metric, e);
                return Double.NaN;
            }
        }).strongReference(true).description(description).register(registry);
    }
}
