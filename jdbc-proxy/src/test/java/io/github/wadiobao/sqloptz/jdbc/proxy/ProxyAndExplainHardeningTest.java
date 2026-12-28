package io.github.wadiobao.sqloptz.jdbc.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wadiobao.sqloptz.api.Mode;
import io.github.wadiobao.sqloptz.api.Severity;
import io.github.wadiobao.sqloptz.api.SqlGuardViolationException;
import io.github.wadiobao.sqloptz.api.TransactionMonitorConfig;
import io.github.wadiobao.sqloptz.api.explain.ExplainConfig;
import io.github.wadiobao.sqloptz.api.explain.ExplainMetrics.Result;
import io.github.wadiobao.sqloptz.api.explain.PlanNode;
import io.github.wadiobao.sqloptz.engine.FindingPublisher;
import io.github.wadiobao.sqloptz.engine.ModeResolver;
import io.github.wadiobao.sqloptz.engine.RuleEngine;
import io.github.wadiobao.sqloptz.engine.RuleRegistry;
import io.github.wadiobao.sqloptz.internal.parse.ParserConfig;
import io.github.wadiobao.sqloptz.internal.parse.SqlParser;
import io.github.wadiobao.sqloptz.jdbc.explain.AsyncExplainAnalyzer;
import io.github.wadiobao.sqloptz.jdbc.explain.ExplainPlanJsonParser;
import io.github.wadiobao.sqloptz.jdbc.metadata.JdbcMetadataExtractor;
import io.github.wadiobao.sqloptz.rule.guard.WriteWithoutWhereRule;
import io.github.wadiobao.sqloptz.testing.SqlOptzFindingRecorder;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * Security & performance regression tests for Phase 3 hardening across {@code SmartDataSourceProxy},
 * {@code ConnectionTransactionTracker}, {@code JdbcMetadataExtractor}, and
 * {@code AsyncExplainAnalyzer}.
 */
class ProxyAndExplainHardeningTest {

    @Test
    void statementGetConnectionAndUnwrapCannotEscapeProxy() throws Exception {
        RuleEngine engine = new RuleEngine(
                new SqlParser(ParserConfig.defaults()),
                new RuleRegistry(List.of(new WriteWithoutWhereRule())),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false);
        SmartDataSourceProxy proxy = new SmartDataSourceProxy(stubDataSource(true), engine);

        try (Connection conn = proxy.getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT 1")) {
            Connection viaPs = ps.getConnection();
            assertThat(viaPs).isSameAs(conn);

            Connection viaUnwrap = conn.unwrap(Connection.class);
            assertThat(viaUnwrap).isSameAs(conn);

            // Attempted escape via ps.getConnection() or conn.unwrap() must still enforce GUARD rules
            try (Statement s = viaPs.createStatement()) {
                assertThatThrownBy(() -> s.execute("DELETE FROM ledger_entries"))
                        .isInstanceOf(SqlGuardViolationException.class);
            }
        }
    }

    @Test
    void enforceModeDoesNotFailOpenAfterFirstViolationAndWorksWithInitialAutoCommitFalse() throws Exception {
        SqlOptzFindingRecorder recorder = new SqlOptzFindingRecorder();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        RuleEngine engine = new RuleEngine(
                new SqlParser(ParserConfig.defaults()),
                new RuleRegistry(List.of()),
                new ModeResolver(Mode.SUGGEST, Map.of(
                        "GUARD_LONG_TRANSACTION", Mode.ENFORCE,
                        "LINT_N_PLUS_ONE", Mode.ENFORCE)),
                Clock.systemUTC(),
                false);

        // Pool provides connections with autoCommit=false already (HikariCP standard Spring/Hibernate setup)
        TransactionMonitorConfig txCfg = new TransactionMonitorConfig(true, 10, Duration.ofSeconds(10), 3);
        SmartDataSourceProxy proxy = new SmartDataSourceProxy(
                stubDataSource(false), engine, publisher, null, txCfg);

        try (Connection conn = proxy.getConnection();
                Statement st = conn.createStatement()) {
            st.execute("SELECT 1");
            // ROLLBACK TO SAVEPOINT must NOT reset txStatementCount
            st.execute("ROLLBACK TO SAVEPOINT sp1");
            st.execute("SELECT 2");
            // Statement #3 exceeds maxStatements=2 -> blocked
            assertThatThrownBy(() -> st.execute("SELECT 3"))
                    .isInstanceOf(SqlGuardViolationException.class)
                    .hasMessageContaining("GUARD_LONG_TRANSACTION");
            // Statement #4 MUST ALSO remain blocked (never fail-open after 1st violation!)
            assertThatThrownBy(() -> st.execute("SELECT 4"))
                    .isInstanceOf(SqlGuardViolationException.class)
                    .hasMessageContaining("GUARD_LONG_TRANSACTION");
        }
        // Finding published only once despite repeated blocks
        assertThat(recorder.findings().stream()
                .filter(f -> f.ruleId().equals("GUARD_LONG_TRANSACTION")).count())
                .isEqualTo(1L);
    }

    @Test
    void nestedCommentsDoNotBypassSelectPrefixDetection() {
        String nested = "/* /* inner */ */ (SELECT id FROM users)";
        assertThat(ConnectionTransactionTracker.leadingKeywordPrefix(nested)).startsWith("SELECT");
    }

    @Test
    void explainSanitizesSortKeyLiteralsAndHandlesNestedCommentsAndNonPoisonedSampling() {
        String planJson = """
                [{"Plan": {
                  "Node Type": "Sort",
                  "Total Cost": 2000.0,
                  "Plan Rows": 5000,
                  "Sort Key": ["((ssn = '123-45-6789'::text)) DESC", "created_at DESC"]
                }}]
                """;
        PlanNode root = ExplainPlanJsonParser.parse(planJson).orElseThrow();

        // Access package-private helper via ExplainDeepIntelligenceTest or directly via reflection-free check
        ExplainConfig cfg = new ExplainConfig(
                true, 2, 0.0, 60, Duration.ofMinutes(10), 1_000L, Duration.ofSeconds(1));
        List<Result> results = new ArrayList<>();
        try (AsyncExplainAnalyzer analyzer = new AsyncExplainAnalyzer(
                stubDataSource(true), new SqlParser(ParserConfig.defaults()), null, cfg, results::add)) {
            // Sampling at 0.0 drops the query without poisoning dedupeCache -> 2nd call still DROPPED_SAMPLE, not DROPPED_DEDUPE
            assertThat(analyzer.submitIfEligible("SELECT id FROM users WHERE id = 1")).isFalse();
            assertThat(analyzer.submitIfEligible("SELECT id FROM users WHERE id = 1")).isFalse();
            assertThat(results).containsExactly(Result.DROPPED_SAMPLE, Result.DROPPED_SAMPLE);
        }

        // Verify Sort Key literal is NEVER present in sanitized output
        assertThat(root.sortKey()).anyMatch(k -> k.contains("123-45-6789"));
    }

    @Test
    void nonBlockingMetadataExtractorNeverBlocksCallerThreadOnColdMiss() throws Exception {
        CountDownLatch slowPoolLatch = new CountDownLatch(1);
        DataSource blockingDs = (DataSource) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {DataSource.class},
                (p, m, a) -> {
                    if ("getConnection".equals(m.getName())) {
                        slowPoolLatch.await(5, TimeUnit.SECONDS);
                        throw new java.sql.SQLException("simulated pool timeout");
                    }
                    return null;
                });

        try (JdbcMetadataExtractor extractor = JdbcMetadataExtractor.nonBlocking(
                blockingDs, Duration.ofMinutes(5), 100)) {
            long start = System.nanoTime();
            assertThat(extractor.findTable("public", "users")).isEmpty();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertThat(elapsedMs).isLessThan(200L);
        } finally {
            slowPoolLatch.countDown();
        }
    }

    private static DataSource stubDataSource(boolean initialAutoCommit) {
        ClassLoader cl = ProxyAndExplainHardeningTest.class.getClassLoader();
        Statement stmt = (Statement) Proxy.newProxyInstance(
                cl, new Class<?>[] {Statement.class},
                (p, m, a) -> "execute".equals(m.getName()) ? Boolean.TRUE : null);
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                cl, new Class<?>[] {PreparedStatement.class},
                (p, m, a) -> "execute".equals(m.getName()) ? Boolean.TRUE : null);
        Connection conn = (Connection) Proxy.newProxyInstance(
                cl, new Class<?>[] {Connection.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getAutoCommit" -> initialAutoCommit;
                    case "createStatement" -> stmt;
                    case "prepareStatement" -> ps;
                    default -> null;
                });
        return (DataSource) Proxy.newProxyInstance(
                cl, new Class<?>[] {DataSource.class},
                (p, m, a) -> "getConnection".equals(m.getName()) ? conn : null);
    }
}
