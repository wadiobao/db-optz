package io.github.wadiobao.dboptz.jdbc.explain;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics.Result;
import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.sql.api.explain.ExplainConfig;
import io.github.wadiobao.dboptz.sql.api.explain.PlanNode;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class AsyncExplainAnalyzerTest {

    @Test
    void deduplicatesRateLimitsAndSkipsNonSelectStatements() {
        List<Result> events = new CopyOnWriteArrayList<>();
        CachingSqlParser parser = CachingSqlParser.create(ParserConfig.defaults());
        ExplainConfig config = new ExplainConfig(
                true, 2, 1.0, 2, Duration.ofMinutes(5), 1_000L, Duration.ofMillis(500));
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-25T10:00:00Z"), ZoneOffset.UTC);

        PlanNode indexScan = new PlanNode("Index Scan", "users", 1.0, 10.0, List.of());
        ExplainDialect stubDialect = stubExplainDialect(indexScan, null);
        DataSource stubDs = stubDataSource();

        try (AsyncExplainAnalyzer analyzer = new AsyncExplainAnalyzer(
                stubDs, parser, null, config, events::add, SchemaMetadata.EMPTY,
                fixedClock, OptzCacheFactory.defaultFactory(), stubDialect)) {

            assertThat(analyzer.submitIfEligible("DELETE FROM users WHERE id = 1")).isFalse();

            assertThat(analyzer.submitIfEligible("SELECT id FROM users WHERE id = 1")).isTrue();
            assertThat(analyzer.submitIfEligible("SELECT id FROM users WHERE id = 1")).isFalse();
            assertThat(events).contains(Result.DROPPED_DEDUPE);

            assertThat(analyzer.submitIfEligible("SELECT id FROM users WHERE id = 2")).isTrue();
            assertThat(analyzer.submitIfEligible("SELECT id FROM users WHERE id = 3")).isFalse();
            assertThat(events).contains(Result.DROPPED_RATE_LIMIT);
        }
    }

    @Test
    void emitsFindingOnLargeSeqScanAndDropsWhenSemaphoreBusy() throws Exception {
        List<Result> events = new CopyOnWriteArrayList<>();
        List<Finding> findings = new CopyOnWriteArrayList<>();
        CountDownLatch findingLatch = new CountDownLatch(1);
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(f -> {
            findings.add(f);
            findingLatch.countDown();
        }));

        PlanNode seqScanPlan = new PlanNode("Seq Scan", "orders", 9500.0, 500.0, List.of());
        CountDownLatch holdWorker = new CountDownLatch(1);
        ExplainDialect slowDialect = stubExplainDialect(seqScanPlan, holdWorker);
        DataSource stubDs = stubDataSource();

        ExplainConfig config = new ExplainConfig(
                true, 1, 1.0, 100, Duration.ZERO, 1_000L, Duration.ofMillis(500));
        try (AsyncExplainAnalyzer analyzer = new AsyncExplainAnalyzer(
                stubDs, CachingSqlParser.create(ParserConfig.defaults()), publisher, config, events::add,
                SchemaMetadata.EMPTY, Clock.systemUTC(), OptzCacheFactory.defaultFactory(), slowDialect)) {

            assertThat(analyzer.submitIfEligible("SELECT id FROM orders WHERE status = 'NEW'")).isTrue();
            assertThat(analyzer.submitIfEligible("SELECT id FROM orders WHERE status = 'OLD'")).isFalse();
            assertThat(events).contains(Result.DROPPED_BUSY);

            holdWorker.countDown();
            assertThat(findingLatch.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(findings)
                    .hasSize(1)
                    .first()
                    .satisfies(f -> {
                        assertThat(f.ruleId()).isEqualTo(AsyncExplainAnalyzer.RULE_ID);
                        assertThat(f.severity()).isEqualTo(Severity.WARN);
                        assertThat(f.message()).contains("orders");
                    });
        }
    }

    private static ExplainDialect stubExplainDialect(PlanNode plan, CountDownLatch gate) {
        return new ExplainDialect() {
            @Override
            public String dialectId() {
                return "stub";
            }

            @Override
            public boolean matches(String databaseProductName) {
                return true;
            }

            @Override
            public ExplainOutcome explain(Connection conn, String sql, int timeoutSeconds) {
                if (gate != null) {
                    try {
                        gate.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return ExplainOutcome.ok(plan);
            }
        };
    }

    private static DataSource stubDataSource() {
        ClassLoader cl = AsyncExplainAnalyzerTest.class.getClassLoader();
        Connection conn = (Connection) Proxy.newProxyInstance(
                cl, new Class<?>[] {Connection.class}, (cp, cm, ca) -> null);
        return (DataSource) Proxy.newProxyInstance(
                cl, new Class<?>[] {DataSource.class},
                (p, m, a) -> "getConnection".equals(m.getName()) ? conn : null);
    }
}
