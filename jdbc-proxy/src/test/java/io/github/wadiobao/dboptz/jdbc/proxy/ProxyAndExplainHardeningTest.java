package io.github.wadiobao.dboptz.jdbc.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.Effects;
import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementKind;
import io.github.wadiobao.dboptz.sql.api.TransactionMonitorConfig;
import io.github.wadiobao.dboptz.sql.api.explain.ExplainConfig;
import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics.Result;
import io.github.wadiobao.dboptz.sql.api.explain.PlanNode;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.api.parse.SqlStatementParser;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import io.github.wadiobao.dboptz.jdbc.explain.AsyncExplainAnalyzer;
import io.github.wadiobao.dboptz.jdbc.metadata.JdbcMetadataExtractor;
import io.github.wadiobao.dboptz.sql.rule.guard.WriteWithoutWhereRule;
import io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
                CachingSqlParser.create(ParserConfig.defaults()),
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

    interface VendorDataSource extends DataSource {
    }

    interface VendorConnection extends Connection {
    }

    interface VendorStatement extends Statement {
    }

    interface VendorPreparedStatement extends PreparedStatement {
    }

    interface VendorCallableStatement extends CallableStatement {
    }

    interface VendorResultSet extends ResultSet {
    }

    interface VendorDatabaseMetaData extends DatabaseMetaData {
    }

    @Test
    void closesAllJdbcProxyEscapesResultSetMetaDataAndVendorUnwrap() throws Exception {
        AtomicInteger driverExecutions = new AtomicInteger();
        DataSource vendorDs = vendorStubDataSource(driverExecutions);
        RuleEngine engine = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of(new WriteWithoutWhereRule())),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false);
        SmartDataSourceProxy proxy = new SmartDataSourceProxy(vendorDs, engine);

        // 1. SmartDataSourceProxy blocks vendor unwrap by default
        assertThat(proxy.isWrapperFor(SmartDataSourceProxy.class)).isTrue();
        assertThat(proxy.isWrapperFor(DataSource.class)).isTrue();
        assertThat(proxy.isWrapperFor(VendorDataSource.class)).isFalse();
        assertThatThrownBy(() -> proxy.unwrap(VendorDataSource.class))
                .isInstanceOf(SQLException.class);

        try (Connection conn = proxy.getConnection();
                Statement stmt = conn.createStatement();
                PreparedStatement ps = conn.prepareStatement("SELECT 1");
                CallableStatement cs = conn.prepareCall("SELECT 1")) {

            // 2. ResultSet.getStatement() cannot escape to raw Statement/PreparedStatement/CallableStatement
            ResultSet stmtRs = stmt.executeQuery("SELECT 1");
            assertThat(stmtRs.getStatement()).isSameAs(stmt);
            assertThatThrownBy(() -> stmtRs.getStatement().execute("DELETE FROM users"))
                    .isInstanceOf(SqlGuardViolationException.class);

            ResultSet genKeys = stmt.getGeneratedKeys();
            assertThat(genKeys.getStatement()).isSameAs(stmt);
            assertThatThrownBy(() -> genKeys.getStatement().execute("DELETE FROM users"))
                    .isInstanceOf(SqlGuardViolationException.class);

            ResultSet psRs = ps.executeQuery();
            assertThat(psRs.getStatement()).isSameAs(ps);
            assertThatThrownBy(() -> psRs.getStatement().execute("DELETE FROM users"))
                    .isInstanceOf(SqlGuardViolationException.class);

            ResultSet csRs = cs.executeQuery();
            assertThat(csRs.getStatement()).isSameAs(cs);
            assertThatThrownBy(() -> csRs.getStatement().execute("DELETE FROM users"))
                    .isInstanceOf(SqlGuardViolationException.class);

            // 3. DatabaseMetaData.getConnection() and metadata ResultSet.getStatement() cannot escape
            DatabaseMetaData meta = conn.getMetaData();
            assertThat(meta.getConnection()).isSameAs(conn);
            try (Statement fromMeta = meta.getConnection().createStatement()) {
                assertThatThrownBy(() -> fromMeta.execute("DELETE FROM users"))
                        .isInstanceOf(SqlGuardViolationException.class);
            }
            ResultSet tablesRs = meta.getTables(null, null, "users", null);
            assertThatThrownBy(() -> tablesRs.getStatement().execute("DELETE FROM users"))
                    .isInstanceOf(SqlGuardViolationException.class);

            // 4. Vendor unwrap() and isWrapperFor() are blocked across every JDBC proxy type
            assertThat(conn.isWrapperFor(VendorConnection.class)).isFalse();
            assertThatThrownBy(() -> conn.unwrap(VendorConnection.class)).isInstanceOf(SQLException.class);

            assertThat(stmt.isWrapperFor(VendorStatement.class)).isFalse();
            assertThatThrownBy(() -> stmt.unwrap(VendorStatement.class)).isInstanceOf(SQLException.class);

            assertThat(ps.isWrapperFor(VendorPreparedStatement.class)).isFalse();
            assertThatThrownBy(() -> ps.unwrap(VendorPreparedStatement.class)).isInstanceOf(SQLException.class);

            assertThat(cs.isWrapperFor(VendorCallableStatement.class)).isFalse();
            assertThatThrownBy(() -> cs.unwrap(VendorCallableStatement.class)).isInstanceOf(SQLException.class);

            assertThat(stmtRs.isWrapperFor(VendorResultSet.class)).isFalse();
            assertThatThrownBy(() -> stmtRs.unwrap(VendorResultSet.class)).isInstanceOf(SQLException.class);
            assertThat(stmtRs.isWrapperFor(ResultSet.class)).isTrue();
            assertThat(stmtRs.unwrap(ResultSet.class)).isSameAs(stmtRs);

            assertThat(meta.isWrapperFor(VendorDatabaseMetaData.class)).isFalse();
            assertThatThrownBy(() -> meta.unwrap(VendorDatabaseMetaData.class)).isInstanceOf(SQLException.class);
            assertThat(meta.isWrapperFor(DatabaseMetaData.class)).isTrue();
            assertThat(meta.unwrap(DatabaseMetaData.class)).isSameAs(meta);
        }

        // Only the 3 allowed SELECT 1 calls reached the driver; zero DELETEs escaped
        assertThat(driverExecutions.get()).isEqualTo(3);

        // 5. Explicit opt-in allowVendorUnwrap=true restores vendor unwrap delegation
        SmartDataSourceProxy optInProxy = new SmartDataSourceProxy(
                vendorDs, engine, null, null, TransactionMonitorConfig.disabled(), true);
        assertThat(optInProxy.isAllowVendorUnwrap()).isTrue();
        assertThat(optInProxy.isWrapperFor(VendorDataSource.class)).isTrue();
        assertThat(optInProxy.unwrap(VendorDataSource.class)).isSameAs(vendorDs);
        try (Connection conn = optInProxy.getConnection();
                Statement stmt = conn.createStatement()) {
            assertThat(conn.isWrapperFor(VendorConnection.class)).isTrue();
            assertThat(conn.unwrap(VendorConnection.class)).isInstanceOf(VendorConnection.class);
            assertThat(stmt.isWrapperFor(VendorStatement.class)).isTrue();
            assertThat(stmt.unwrap(VendorStatement.class)).isInstanceOf(VendorStatement.class);
        }
    }

    @Test
    void skipsAutoCommitAndDuplicateParseWhenTxMonitorDisabledAndOnBatchAdd() throws Exception {
        AtomicInteger getAutoCommitCalls = new AtomicInteger();
        AtomicInteger parseCalls = new AtomicInteger();
        SqlStatementParser countingParser = new SqlStatementParser() {
            private final SqlStatementParser delegate = CachingSqlParser.create(ParserConfig.defaults());

            @Override
            public SqlStatementInfo parse(String sql) {
                parseCalls.incrementAndGet();
                return delegate.parse(sql);
            }

            @Override
            public io.github.wadiobao.dboptz.kernel.api.cache.CacheStatsSnapshot cacheStats() {
                return delegate.cacheStats();
            }
        };
        DataSource ds = autoCommitCountingDataSource(getAutoCommitCalls);
        RuleEngine engine = new RuleEngine(
                countingParser,
                new RuleRegistry(List.of(new WriteWithoutWhereRule())),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false);

        // 1. txConfig disabled & explainAnalyzer == null -> 0 getAutoCommit() calls, 1 parse per execute
        SmartDataSourceProxy disabledTxProxy = new SmartDataSourceProxy(
                ds, engine, null, null, TransactionMonitorConfig.disabled());
        try (Connection conn = disabledTxProxy.getConnection();
                Statement stmt = conn.createStatement();
                PreparedStatement ps = conn.prepareStatement("SELECT 1")) {
            assertThat(getAutoCommitCalls.get()).isZero();
            conn.setAutoCommit(false);
            stmt.execute("SELECT 1");
            ps.executeQuery();
            conn.commit();
            conn.rollback();
        }
        assertThat(getAutoCommitCalls.get()).isZero();
        assertThat(parseCalls.get()).isEqualTo(2);

        // 2. txConfig enabled -> addBatch() still skips secondary engine.parse(sql)
        parseCalls.set(0);
        TransactionMonitorConfig enabledTx = new TransactionMonitorConfig(true, 10, Duration.ofSeconds(10), 100);
        SmartDataSourceProxy enabledTxProxy = new SmartDataSourceProxy(ds, engine, null, null, enabledTx);
        try (Connection conn = enabledTxProxy.getConnection();
                PreparedStatement ps = conn.prepareStatement("INSERT INTO users (id) VALUES (?)")) {
            assertThat(getAutoCommitCalls.get()).isEqualTo(1);
            for (int i = 0; i < 5; i++) {
                ps.setInt(1, i);
                ps.addBatch();
            }
            ps.executeBatch();
        }
        // Perf P2 #5: param-insensitive INSERT batch evaluates only once on row 1, skipping rows 2..5!
        assertThat(parseCalls.get()).isEqualTo(1);

        // 3. txConfig enabled -> regular execute() ALSO parses exactly once by reusing Outcome.statementInfo()
        parseCalls.set(0);
        try (Connection conn = enabledTxProxy.getConnection();
                Statement stmt = conn.createStatement()) {
            stmt.execute("SELECT 1");
            stmt.execute("SELECT 2");
        }
        assertThat(parseCalls.get()).isEqualTo(2);
    }

    @Test
    void enforceModeDoesNotFailOpenAfterFirstViolationAndWorksWithInitialAutoCommitFalse() throws Exception {
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        RuleEngine engine = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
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

        // Sec P2 #21: interleaved whitespace & comments cannot bypass START TRANSACTION or ROLLBACK TO SAVEPOINT
        assertThat(ConnectionTransactionTracker.leadingKeywordPrefix("START   TRANSACTION"))
                .startsWith("START TRANSACTION");
        assertThat(ConnectionTransactionTracker.leadingKeywordPrefix("ROLLBACK /* keep */ TO SAVEPOINT sp1"))
                .startsWith("ROLLBACK TO SAVEPOINT");
        assertThat(ConnectionTransactionTracker.leadingKeywordPrefix("ROLLBACK -- c\n WORK /* c */ TO SAVEPOINT sp2"))
                .startsWith("ROLLBACK WORK TO SAVEPOINT");
    }

    @Test
    void enforcedLongTransactionEmitsErrorSeverityToDefaultSiemAuditListener() {
        List<String> siemLines = new ArrayList<>();
        io.github.wadiobao.dboptz.kernel.audit.AuditLogListener audit =
                new io.github.wadiobao.dboptz.kernel.audit.AuditLogListener(
                        io.github.wadiobao.dboptz.kernel.api.Severity.ERROR, siemLines::add);
        io.github.wadiobao.dboptz.kernel.engine.FindingPublisher pub =
                new io.github.wadiobao.dboptz.kernel.engine.FindingPublisher(
                        io.github.wadiobao.dboptz.kernel.api.Severity.WARN, Duration.ZERO, List.of(audit));
        RuleEngine eng = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of()),
                new ModeResolver(Mode.ENFORCE, Map.of("GUARD_LONG_TRANSACTION", Mode.ENFORCE)),
                Clock.systemUTC(),
                false);
        TransactionMonitorConfig txCfg = new TransactionMonitorConfig(true, 100, Duration.ofMinutes(5), 2);
        ConnectionTransactionTracker tracker = new ConnectionTransactionTracker(
                txCfg, eng, pub, Clock.systemUTC(), true);

        try {
            tracker.onBeforeExecute("START  TRANSACTION", "tx1", false);
            tracker.onBeforeExecute("SELECT 1", "s1", false);
            tracker.onBeforeExecute("ROLLBACK /* keep */ TO SAVEPOINT sp1", "s2", false);
            // Transaction must still be active (count = 3 > max 2) -> ENFORCE blocks & emits ERROR to SIEM!
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> tracker.onBeforeExecute("SELECT 2", "s3", false))
                    .isInstanceOf(io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException.class);
        } catch (java.sql.SQLException e) {
            throw new AssertionError(e);
        }
        assertThat(siemLines).hasSize(1);
        assertThat(siemLines.get(0))
                .contains("\"ruleId\":\"GUARD_LONG_TRANSACTION\"")
                .contains("\"severity\":\"ERROR\"");
    }

    @Test
    void explainSanitizesSortKeyLiteralsAndHandlesNestedCommentsAndNonPoisonedSampling() {
        PlanNode root = new PlanNode(
                "Sort", null, 5000.0, 2000.0, List.of(),
                0.0, 0, null, null, null, null,
                List.of("((ssn = '123-45-6789'::text)) DESC", "created_at DESC"));

        ExplainConfig cfg = new ExplainConfig(
                true, 2, 0.0, 60, Duration.ofMinutes(10), 1_000L, Duration.ofSeconds(1));
        List<Result> results = new ArrayList<>();
        try (AsyncExplainAnalyzer analyzer = new AsyncExplainAnalyzer(
                stubDataSource(true), CachingSqlParser.create(ParserConfig.defaults()), null, cfg, results::add)) {
            assertThat(analyzer.submitIfEligible("SELECT id FROM users WHERE id = 1")).isFalse();
            assertThat(analyzer.submitIfEligible("SELECT id FROM users WHERE id = 1")).isFalse();
            assertThat(results).containsExactly(Result.DROPPED_SAMPLE, Result.DROPPED_SAMPLE);
        }

        String sanitized = AsyncExplainAnalyzer.sanitizeSortKeys(root.sortKey());
        assertThat(sanitized).doesNotContain("123-45-6789").contains("<expr>").contains("created_at DESC");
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

    private static DataSource vendorStubDataSource(AtomicInteger driverExecutions) {
        ClassLoader cl = ProxyAndExplainHardeningTest.class.getClassLoader();
        Statement[] rawStmtRef = new Statement[1];
        Connection[] rawConnRef = new Connection[1];

        VendorResultSet rawRs = (VendorResultSet) Proxy.newProxyInstance(
                cl, new Class<?>[] {VendorResultSet.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getStatement" -> rawStmtRef[0];
                    case "isWrapperFor" -> ((Class<?>) a[0]).isInstance(p);
                    case "unwrap" -> ((Class<?>) a[0]).cast(p);
                    default -> m.getReturnType() == boolean.class ? false : null;
                });
        VendorStatement rawStmt = (VendorStatement) Proxy.newProxyInstance(
                cl, new Class<?>[] {VendorStatement.class},
                (p, m, a) -> {
                    if (m.getName().startsWith("execute")) {
                        driverExecutions.incrementAndGet();
                    }
                    return switch (m.getName()) {
                        case "executeQuery", "getResultSet", "getGeneratedKeys" -> rawRs;
                        case "execute" -> Boolean.TRUE;
                        case "getConnection" -> rawConnRef[0];
                        case "isWrapperFor" -> ((Class<?>) a[0]).isInstance(p);
                        case "unwrap" -> ((Class<?>) a[0]).cast(p);
                        default -> m.getReturnType() == boolean.class ? false : null;
                    };
                });
        rawStmtRef[0] = rawStmt;
        VendorPreparedStatement rawPs = (VendorPreparedStatement) Proxy.newProxyInstance(
                cl, new Class<?>[] {VendorPreparedStatement.class},
                (p, m, a) -> {
                    if (m.getName().startsWith("execute")) {
                        driverExecutions.incrementAndGet();
                    }
                    return switch (m.getName()) {
                        case "executeQuery", "getResultSet", "getGeneratedKeys" -> rawRs;
                        case "execute" -> Boolean.TRUE;
                        case "getConnection" -> rawConnRef[0];
                        case "isWrapperFor" -> ((Class<?>) a[0]).isInstance(p);
                        case "unwrap" -> ((Class<?>) a[0]).cast(p);
                        default -> m.getReturnType() == boolean.class ? false : null;
                    };
                });
        VendorCallableStatement rawCs = (VendorCallableStatement) Proxy.newProxyInstance(
                cl, new Class<?>[] {VendorCallableStatement.class},
                (p, m, a) -> {
                    if (m.getName().startsWith("execute")) {
                        driverExecutions.incrementAndGet();
                    }
                    return switch (m.getName()) {
                        case "executeQuery", "getResultSet", "getGeneratedKeys" -> rawRs;
                        case "execute" -> Boolean.TRUE;
                        case "getConnection" -> rawConnRef[0];
                        case "isWrapperFor" -> ((Class<?>) a[0]).isInstance(p);
                        case "unwrap" -> ((Class<?>) a[0]).cast(p);
                        default -> m.getReturnType() == boolean.class ? false : null;
                    };
                });
        VendorDatabaseMetaData rawMeta = (VendorDatabaseMetaData) Proxy.newProxyInstance(
                cl, new Class<?>[] {VendorDatabaseMetaData.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getConnection" -> rawConnRef[0];
                    case "getTables" -> rawRs;
                    case "isWrapperFor" -> ((Class<?>) a[0]).isInstance(p);
                    case "unwrap" -> ((Class<?>) a[0]).cast(p);
                    default -> m.getReturnType() == boolean.class ? false : null;
                });
        VendorConnection rawConn = (VendorConnection) Proxy.newProxyInstance(
                cl, new Class<?>[] {VendorConnection.class},
                (p, m, a) -> switch (m.getName()) {
                    case "createStatement" -> rawStmt;
                    case "prepareStatement" -> rawPs;
                    case "prepareCall" -> rawCs;
                    case "getMetaData" -> rawMeta;
                    case "getAutoCommit" -> Boolean.TRUE;
                    case "isWrapperFor" -> ((Class<?>) a[0]).isInstance(p);
                    case "unwrap" -> ((Class<?>) a[0]).cast(p);
                    default -> m.getReturnType() == boolean.class ? false : null;
                });
        rawConnRef[0] = rawConn;
        return (VendorDataSource) Proxy.newProxyInstance(
                cl, new Class<?>[] {VendorDataSource.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getConnection" -> rawConn;
                    case "isWrapperFor" -> ((Class<?>) a[0]).isInstance(p);
                    case "unwrap" -> ((Class<?>) a[0]).cast(p);
                    default -> m.getReturnType() == boolean.class ? false : null;
                });
    }

    private static DataSource autoCommitCountingDataSource(AtomicInteger getAutoCommitCalls) {
        ClassLoader cl = ProxyAndExplainHardeningTest.class.getClassLoader();
        Statement stmt = (Statement) Proxy.newProxyInstance(
                cl, new Class<?>[] {Statement.class},
                (p, m, a) -> "execute".equals(m.getName()) ? Boolean.TRUE : null);
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                cl, new Class<?>[] {PreparedStatement.class},
                (p, m, a) -> switch (m.getName()) {
                    case "execute" -> Boolean.TRUE;
                    case "executeBatch" -> new int[] {1};
                    default -> null;
                });
        Connection conn = (Connection) Proxy.newProxyInstance(
                cl, new Class<?>[] {Connection.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getAutoCommit" -> {
                        getAutoCommitCalls.incrementAndGet();
                        yield Boolean.TRUE;
                    }
                    case "createStatement" -> stmt;
                    case "prepareStatement" -> ps;
                    default -> null;
                });
        return (DataSource) Proxy.newProxyInstance(
                cl, new Class<?>[] {DataSource.class},
                (p, m, a) -> "getConnection".equals(m.getName()) ? conn : null);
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
