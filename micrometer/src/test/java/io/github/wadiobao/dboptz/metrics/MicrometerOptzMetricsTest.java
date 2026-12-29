package io.github.wadiobao.dboptz.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics.Result;
import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.cache.CacheStatsProvider;
import io.github.wadiobao.dboptz.kernel.api.cache.CacheStatsSnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class MicrometerOptzMetricsTest {

    @Test
    void recordsEvaluationsFindingsExplainAndParserCacheStats() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MicrometerOptzMetrics metrics = new MicrometerOptzMetrics(registry);

        metrics.recordEvaluation(true);
        metrics.recordEvaluation(true);
        metrics.recordEvaluation(false);

        metrics.onFinding(new Finding(
                "LINT_SELECT_STAR", Severity.INFO, Mode.SUGGEST, "abc123",
                "SELECT * returns every column", "List columns", null, Instant.now()));

        metrics.record(Result.SUBMITTED);
        metrics.record(Result.SEQ_SCAN);
        metrics.record(Result.DROPPED_DEDUPE);

        AtomicLong hits = new AtomicLong(1);
        AtomicLong misses = new AtomicLong(1);
        CacheStatsProvider cacheProvider = () -> new CacheStatsSnapshot(hits.get(), misses.get(), 0, 1);
        metrics.bindParserCache(cacheProvider);

        assertThat(registry.get("dboptz.evaluations.total").tag("outcome", "allowed").counter().count())
                .isEqualTo(2.0);
        assertThat(registry.get("dboptz.evaluations.total").tag("outcome", "blocked").counter().count())
                .isEqualTo(1.0);
        assertThat(registry.get("dboptz.findings.total")
                .tag("rule", "LINT_SELECT_STAR")
                .tag("severity", "INFO")
                .tag("mode", "SUGGEST")
                .counter().count()).isEqualTo(1.0);
        assertThat(registry.get("dboptz.explain.total").tag("result", "submitted").counter().count())
                .isEqualTo(1.0);
        assertThat(registry.get("dboptz.explain.total").tag("result", "seq_scan").counter().count())
                .isEqualTo(1.0);
        assertThat(registry.get("dboptz.explain.total").tag("result", "dropped_dedupe").counter().count())
                .isEqualTo(1.0);
        assertThat(registry.get("dboptz.parser.cache.hits").functionCounter().count())
                .isGreaterThanOrEqualTo(1.0);
        assertThat(registry.get("dboptz.parser.cache.misses").functionCounter().count())
                .isGreaterThanOrEqualTo(1.0);
    }
}
