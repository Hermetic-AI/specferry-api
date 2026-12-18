package io.specferry.apps.server.metrics;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link SpecFerryMetrics} 单元测试（P2-03）：数据库 Gauge 实时取值、查询失败回落 0、
 * 无 JdbcTemplate/无 MeterRegistry 安全跳过、进程内计数器暴露。
 */
class SpecFerryMetricsTest {

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    private static double gaugeValue(SimpleMeterRegistry registry, String name) {
        var gauge = registry.find(name).gauge();
        assertThat(gauge).as("gauge %s", name).isNotNull();
        return gauge.value();
    }

    private static double counterValue(SimpleMeterRegistry registry, String name) {
        var counter = registry.find(name).functionCounter();
        assertThat(counter).as("functionCounter %s", name).isNotNull();
        return counter.count();
    }

    @Test
    void registersDbGaugesReadingLiveValues() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(eq(SpecFerryMetrics.SQL_OUTBOX_BACKLOG), eq(Long.class))).thenReturn(3L);
        when(jdbc.queryForObject(eq(SpecFerryMetrics.SQL_OUTBOX_FAILED), eq(Long.class))).thenReturn(2L);
        when(jdbc.queryForObject(eq(SpecFerryMetrics.SQL_DOC_STATE_COUNT), eq(Long.class), eq("QUEUED")))
                .thenReturn(4L);
        when(jdbc.queryForObject(eq(SpecFerryMetrics.SQL_DOC_STATE_COUNT), eq(Long.class), eq("BUILDING")))
                .thenReturn(1L);
        when(jdbc.queryForObject(eq(SpecFerryMetrics.SQL_DOC_STATE_COUNT), eq(Long.class), eq("READY")))
                .thenReturn(6L);
        when(jdbc.queryForObject(eq(SpecFerryMetrics.SQL_DOC_STATE_COUNT), eq(Long.class), eq("FAILED")))
                .thenReturn(5L);
        when(jdbc.queryForObject(eq(SpecFerryMetrics.SQL_DOC_OLDEST_QUEUED_AGE), eq(Long.class)))
                .thenReturn(42L);
        when(jdbc.queryForObject(eq(SpecFerryMetrics.SQL_DOC_OVERDUE_BUILDING), eq(Long.class)))
                .thenReturn(1L);

        new SpecFerryMetrics(provider(registry), provider(jdbc));

        assertThat(gaugeValue(registry, SpecFerryMetrics.OUTBOX_BACKLOG)).isEqualTo(3.0);
        assertThat(gaugeValue(registry, SpecFerryMetrics.OUTBOX_FAILED)).isEqualTo(2.0);
        assertThat(gaugeValue(registry, SpecFerryMetrics.DOCS_QUEUED)).isEqualTo(4.0);
        assertThat(gaugeValue(registry, SpecFerryMetrics.DOCS_BUILDING)).isEqualTo(1.0);
        assertThat(gaugeValue(registry, SpecFerryMetrics.DOCS_READY)).isEqualTo(6.0);
        assertThat(gaugeValue(registry, SpecFerryMetrics.DOCS_FAILED)).isEqualTo(5.0);
        assertThat(gaugeValue(registry, SpecFerryMetrics.DOCS_OLDEST_QUEUED_AGE_SECONDS)).isEqualTo(42.0);
        assertThat(gaugeValue(registry, SpecFerryMetrics.DOCS_OVERDUE_BUILDING)).isEqualTo(1.0);
        // SQL 常量口径：仅统计 BUILDING 且租约为空或已过期
        assertThat(SpecFerryMetrics.SQL_DOC_OVERDUE_BUILDING)
                .contains("state = 'BUILDING'")
                .contains("lease_until IS NULL OR lease_until < UTC_TIMESTAMP(6)");
    }

    @Test
    void dbFailureIsUnknownUntilSuccessfulScrape() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(eq(SpecFerryMetrics.SQL_OUTBOX_BACKLOG), eq(Long.class)))
                .thenThrow(new IllegalStateException("db down")).thenReturn(0L);
        when(jdbc.queryForObject(eq(SpecFerryMetrics.SQL_DOC_STATE_COUNT), eq(Long.class), eq("QUEUED")))
                .thenThrow(new IllegalStateException("table missing"));
        when(jdbc.queryForObject(eq(SpecFerryMetrics.SQL_DOC_OLDEST_QUEUED_AGE), eq(Long.class)))
                .thenThrow(new IllegalStateException("db down"));
        when(jdbc.queryForObject(eq(SpecFerryMetrics.SQL_DOC_OVERDUE_BUILDING), eq(Long.class)))
                .thenThrow(new IllegalStateException("db down"));

        new SpecFerryMetrics(provider(registry), provider(jdbc));

        assertThat(gaugeValue(registry, SpecFerryMetrics.OUTBOX_BACKLOG)).isNaN();
        assertThat(gaugeValue(registry, SpecFerryMetrics.DOCS_QUEUED)).isNaN();
        assertThat(gaugeValue(registry, SpecFerryMetrics.DOCS_OLDEST_QUEUED_AGE_SECONDS)).isNaN();
        assertThat(gaugeValue(registry, SpecFerryMetrics.DOCS_OVERDUE_BUILDING)).isNaN();
        var last = registry.get(SpecFerryMetrics.LAST_SUCCESS).tag("metric", SpecFerryMetrics.OUTBOX_BACKLOG).gauge();
        assertThat(last.value()).isZero();
        assertThat(registry.get(SpecFerryMetrics.COLLECTION_FAILURES).tag("metric", SpecFerryMetrics.OUTBOX_BACKLOG)
                .counter().count()).isEqualTo(1);
        assertThat(gaugeValue(registry, SpecFerryMetrics.OUTBOX_BACKLOG)).isZero();
        assertThat(last.value()).isPositive();
    }

    @Test
    void missingJdbcTemplateStillRegistersCountersWithoutFailing() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        new SpecFerryMetrics(provider(registry), provider(null));

        assertThat(registry.find(SpecFerryMetrics.OUTBOX_BACKLOG).gauge()).isNull();
        assertThat(registry.find(SpecFerryMetrics.REVISIONS_COMMITTED).functionCounter()).isNotNull();
    }

    @Test
    void missingMeterRegistryIsSafelyIgnored() {
        new SpecFerryMetrics(provider(null), provider(mock(JdbcTemplate.class)));
        new SpecFerryMetrics(null, null);
    }

    @Test
    void staticCountersAreExposedAsFunctionCounters() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new SpecFerryMetrics(provider(registry), provider(null));

        SpecFerryMetrics.recordRevisionCommitted();
        SpecFerryMetrics.recordRevisionConflict();
        SpecFerryMetrics.recordImportLossesBlocked(0);
        SpecFerryMetrics.recordImportLossesBlocked(2);

        assertThat(counterValue(registry, SpecFerryMetrics.REVISIONS_COMMITTED))
                .isEqualTo((double) SpecFerryMetrics.revisionsCommitted());
        assertThat(counterValue(registry, SpecFerryMetrics.REVISIONS_CONFLICTS))
                .isEqualTo((double) SpecFerryMetrics.revisionsConflicts());
        assertThat(counterValue(registry, SpecFerryMetrics.IMPORTS_LOSSES_BLOCKED))
                .isEqualTo((double) SpecFerryMetrics.importsLossesBlocked());
        assertThat(SpecFerryMetrics.revisionsCommitted()).isPositive();
        assertThat(SpecFerryMetrics.importsLossesBlocked()).isGreaterThanOrEqualTo(2L);
    }

    @Test
    void docBuildCountersTrackTotalFailedAndDuration() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new SpecFerryMetrics(provider(registry), provider(null));

        long totalBefore = SpecFerryMetrics.docBuildsTotal();
        long failedBefore = SpecFerryMetrics.docBuildsFailed();
        double durationBefore = SpecFerryMetrics.docBuildDurationSeconds();

        SpecFerryMetrics.recordDocBuild(1500L, true);
        SpecFerryMetrics.recordDocBuild(500L, false);
        SpecFerryMetrics.recordDocBuild(-1L, true);

        assertThat(SpecFerryMetrics.docBuildsTotal()).isEqualTo(totalBefore + 3);
        assertThat(SpecFerryMetrics.docBuildsFailed()).isEqualTo(failedBefore + 1);
        assertThat(SpecFerryMetrics.docBuildDurationSeconds())
                .isEqualTo(durationBefore + 2.0, org.assertj.core.data.Offset.offset(1e-9));

        assertThat(counterValue(registry, SpecFerryMetrics.DOCS_BUILDS_TOTAL))
                .isEqualTo((double) SpecFerryMetrics.docBuildsTotal());
        assertThat(counterValue(registry, SpecFerryMetrics.DOCS_BUILDS_FAILED))
                .isEqualTo((double) SpecFerryMetrics.docBuildsFailed());
        assertThat(counterValue(registry, SpecFerryMetrics.DOCS_BUILD_DURATION_SECONDS_TOTAL))
                .isEqualTo(SpecFerryMetrics.docBuildDurationSeconds(), org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    void recordDocBuildWithoutRegistryIsSafe() {
        long totalBefore = SpecFerryMetrics.docBuildsTotal();
        SpecFerryMetrics.recordDocBuild(10L, false);
        assertThat(SpecFerryMetrics.docBuildsTotal()).isEqualTo(totalBefore + 1);
    }
}
