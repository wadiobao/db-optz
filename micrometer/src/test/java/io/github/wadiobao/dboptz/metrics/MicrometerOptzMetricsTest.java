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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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

    @Test
    void safelyPublishesFindingCountersUnderConcurrentAccessAndCapsRuleCardinality() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MicrometerOptzMetrics metrics = new MicrometerOptzMetrics(registry);

        int threads = 8;
        int distinctRules = 160; // exceeds MAX_FINDING_RULE_SLOTS (128) to exercise both per-rule & overflow slots
        int iterationsPerRule = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                tasks.add(() -> {
                    for (int iter = 0; iter < iterationsPerRule; iter++) {
                        for (int r = 0; r < distinctRules; r++) {
                            Severity sev = Severity.values()[(r + iter) % Severity.values().length];
                            Mode mode = Mode.values()[iter % Mode.values().length];
                            metrics.onFinding(new Finding(
                                    "RULE_" + r, sev, mode, "fp", "msg", null, null, Instant.now()));
                        }
                    }
                    return null;
                });
            }
            List<Future<Void>> futures = pool.invokeAll(tasks);
            for (Future<Void> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        double totalRecorded = registry.find("dboptz.findings.total").counters().stream()
                .mapToDouble(c -> c.count())
                .sum();
        assertThat(totalRecorded).isEqualTo((double) threads * distinctRules * iterationsPerRule);

        long distinctRuleTagValues = registry.find("dboptz.findings.total").counters().stream()
                .map(c -> c.getId().getTag("rule"))
                .distinct()
                .count();
        // 128 dedicated rule slots + 1 "other" overflow bucket = 129 max distinct rule tags
        assertThat(distinctRuleTagValues).isLessThanOrEqualTo(129L);
        double overflowCount = registry.find("dboptz.findings.total").tag("rule", "other").counters().stream()
                .mapToDouble(c -> c.count())
                .sum();
        assertThat(overflowCount).isGreaterThan(0.0);
    }
}
