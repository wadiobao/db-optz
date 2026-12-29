package io.github.wadiobao.dboptz.dialect.postgres;

import io.github.wadiobao.dboptz.jdbc.explain.AsyncExplainAnalyzer;
import io.github.wadiobao.dboptz.jdbc.metadata.JdbcMetadataExtractor;
import io.github.wadiobao.dboptz.jdbc.proxy.SmartDataSourceProxy;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.explain.ExplainConfig;
import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics.Result;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import io.github.wadiobao.dboptz.testkit.PostgresFixture;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AsyncExplainAnalyzerIT {

    @BeforeEach
    void resetDb() {
        PostgresFixture.reset();
        PostgresFixture.execute(
                "CREATE TABLE big_events (id BIGSERIAL PRIMARY KEY, payload TEXT NOT NULL)",
                "INSERT INTO big_events (payload) SELECT 'ev_' || g FROM generate_series(1, 5000) g",
                "ANALYZE big_events",
                "CREATE TABLE small_lookup (id INT PRIMARY KEY, code TEXT NOT NULL)",
                "INSERT INTO small_lookup (id, code) SELECT g, 'c' || g FROM generate_series(1, 10) g",
                "ANALYZE small_lookup");
    }

    @Test
    void detectsSeqScanOnLargeTableAndIgnoresSmallTable() throws Exception {
        List<Finding> findings = new CopyOnWriteArrayList<>();
        List<Result> events = new CopyOnWriteArrayList<>();
        CountDownLatch seqScanLatch = new CountDownLatch(1);
        CountDownLatch smallTableOkLatch = new CountDownLatch(1);

        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(f -> {
            findings.add(f);
            if (AsyncExplainAnalyzer.RULE_ID.equals(f.ruleId())) {
                seqScanLatch.countDown();
            }
        }));

        ExplainConfig config = new ExplainConfig(
                true, 2, 1.0, 60, Duration.ofMinutes(5), 1_000L, Duration.ofSeconds(2));

        try (AsyncExplainAnalyzer analyzer = new AsyncExplainAnalyzer(
                PostgresFixture.dataSource(),
                CachingSqlParser.create(ParserConfig.defaults()),
                publisher,
                config,
                r -> {
                    events.add(r);
                    if (r == Result.OK) {
                        smallTableOkLatch.countDown();
                    }
                })) {

            // Large unindexed table -> triggers EXPLAIN_SEQ_SCAN
            assertThat(analyzer.submitIfEligible("SELECT id, payload FROM big_events")).isTrue();
            assertThat(seqScanLatch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(findings)
                    .extracting(Finding::ruleId)
                    .contains(AsyncExplainAnalyzer.RULE_ID);

            // Small table (< 1000 rows) -> ignored (Result.OK)
            assertThat(analyzer.submitIfEligible("SELECT id, code FROM small_lookup")).isTrue();
            assertThat(smallTableOkLatch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(findings).hasSize(1);
        }
    }
}
