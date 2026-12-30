package io.github.wadiobao.dboptz.bench;

import io.github.wadiobao.dboptz.jdbc.proxy.SmartDataSourceProxy;
import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.metadata.SemanticTagParser;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.metrics.MicrometerOptzMetrics;
import io.github.wadiobao.dboptz.pack.aisandbox.AiSandboxGuardRule;
import io.github.wadiobao.dboptz.pack.aisandbox.ComplexityBudgetRule;
import io.github.wadiobao.dboptz.pack.fintech.rule.BalanceAtomicUpdateRule;
import io.github.wadiobao.dboptz.pack.fintech.rule.LedgerAppendOnlyRule;
import io.github.wadiobao.dboptz.pack.fintech.rule.PiiBulkExportGuardRule;
import io.github.wadiobao.dboptz.pack.fintech.rule.PiiColumnAccessRule;
import io.github.wadiobao.dboptz.pack.fintech.rule.PiiReadAuditRule;
import io.github.wadiobao.dboptz.pack.saas.TenantInsertRequiredRule;
import io.github.wadiobao.dboptz.pack.saas.TenantIsolationRule;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;
import io.github.wadiobao.dboptz.sql.api.TransactionMonitorConfig;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableStatsMetadata;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import io.github.wadiobao.dboptz.sql.engine.Outcome;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
import io.github.wadiobao.dboptz.sql.rule.RulePresets;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/**
 * JMH microbenchmarks measuring per-statement latency and allocation overhead across:
 * <ul>
 *   <li>Raw JDBC baseline vs warm/cold AST parsing,</li>
 *   <li>Populated {@link SchemaMetadata} + all 3 domain packs (Fintech, SaaS, AI Sandbox),</li>
 *   <li>Active {@link FindingPublisher}, {@link TransactionMonitorConfig}, and {@link MicrometerOptzMetrics},</li>
 *   <li>JDBC {@code PreparedStatement.addBatch()} x 100 bulk insert loops,</li>
 *   <li>Multi-threaded cache and metrics contention ({@code @Threads(8)}).</li>
 * </ul>
 *
 * <p>Run with {@code java -jar benchmarks/target/benchmarks.jar -prof gc} to measure {@code B/op}.
 */
@BenchmarkMode({
    org.openjdk.jmh.annotations.Mode.AverageTime,
    org.openjdk.jmh.annotations.Mode.SampleTime
})
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(1)
@State(Scope.Benchmark)
public class SqlOptzBenchmark {

    private static final String SAMPLE_SQL =
            "SELECT u.id, u.email, o.total FROM users u JOIN orders o ON o.user_id = u.id "
                    + "WHERE u.tenant_id = ? AND o.tenant_id = u.tenant_id AND u.id = ? AND o.status = ? "
                    + "ORDER BY o.created_at DESC LIMIT 20 OFFSET 0";

    private static final String BATCH_INSERT_SQL =
            "INSERT INTO orders (id, tenant_id, user_id, status, total) VALUES (?, ?, ?, ?, ?)";

    private DataSource rawDataSource;
    private CachingSqlParser cachedParser;
    private CachingSqlParser missParser;
    private RuleEngine engine;
    private RuleEngine fullPacksWithSchemaEngine;
    private SmartDataSourceProxy proxy;
    private SmartDataSourceProxy fullTelemetryProxy;
    private SmartDataSourceProxy disabledProxy;
    private long missCounter;

    /** Initializes parsers, populated schema metadata, all packs, telemetry, and proxied DataSources. */
    @Setup
    public void setup() {
        rawDataSource = stubDataSource();
        cachedParser = CachingSqlParser.create(ParserConfig.defaults());
        cachedParser.parse(SAMPLE_SQL);
        cachedParser.parse(BATCH_INSERT_SQL);

        missParser = CachingSqlParser.create(new ParserConfig(
                100_000, Duration.ofSeconds(2), 1, Duration.ofSeconds(1)));

        List<SqlRule> baseRules = new ArrayList<>(RulePresets.allRecommended());
        baseRules.add(LedgerAppendOnlyRule.of("ledger_entries"));
        baseRules.add(PiiColumnAccessRule.advisory());

        RuleRegistry baseRegistry = new RuleRegistry(baseRules);
        ModeResolver baseModes = new ModeResolver(Mode.ENFORCE, Map.of());

        engine = new RuleEngine(
                cachedParser,
                baseRegistry,
                baseModes,
                Clock.systemUTC(),
                RuntimeControl.defaultControl(false),
                SchemaMetadata.EMPTY,
                EvaluationMetrics.NOOP);
        proxy = new SmartDataSourceProxy(rawDataSource, engine);

        // Full production-realistic configuration: populated SchemaMetadata + SaaS + AI + Fintech packs
        // + non-empty static ModeResolver overrides + FindingPublisher + Micrometer + TxMonitor.
        SchemaMetadata populatedSchema = buildSampleSchema();
        TenantIsolationRule tenantRule = new TenantIsolationRule(
                "tenant_id", List.of("users", "orders"), List.of(), false, false);
        List<SqlRule> fullRules = new ArrayList<>(RulePresets.allRecommended());
        fullRules.add(tenantRule);
        fullRules.add(new TenantInsertRequiredRule(tenantRule));
        fullRules.add(AiSandboxGuardRule.defaults());
        fullRules.add(ComplexityBudgetRule.defaults());
        fullRules.add(LedgerAppendOnlyRule.of("ledger_entries"));
        fullRules.add(BalanceAtomicUpdateRule.of("wallets.balance"));
        fullRules.add(PiiColumnAccessRule.advisory(PiiColumnAccessRule.DEFAULT_PII_PATTERNS, true));
        fullRules.add(new PiiBulkExportGuardRule(PiiColumnAccessRule.DEFAULT_PII_PATTERNS, 100));
        fullRules.add(new PiiReadAuditRule(PiiColumnAccessRule.DEFAULT_PII_PATTERNS));

        RuleRegistry fullRegistry = new RuleRegistry(fullRules);
        ModeResolver nonEmptyOverrides = new ModeResolver(Mode.ENFORCE, Map.of(
                "GUARD_AI_SANDBOX", Mode.OBSERVE,
                "LINT_PII_COLUMN_ACCESS", Mode.SUGGEST,
                "AUDIT_PII_READ", Mode.OBSERVE));
        MicrometerOptzMetrics metrics = new MicrometerOptzMetrics(new SimpleMeterRegistry());
        FindingPublisher publisher = new FindingPublisher(
                Severity.WARN, Duration.ofSeconds(60), List.of(metrics));

        fullPacksWithSchemaEngine = new RuleEngine(
                cachedParser,
                fullRegistry,
                nonEmptyOverrides,
                Clock.systemUTC(),
                RuntimeControl.defaultControl(false),
                populatedSchema,
                metrics);
        fullTelemetryProxy = new SmartDataSourceProxy(
                rawDataSource,
                fullPacksWithSchemaEngine,
                publisher,
                null,
                TransactionMonitorConfig.defaults());

        RuntimeControl disabledControl = new RuntimeControl(false, false);
        RuleEngine disabledEngine = new RuleEngine(
                cachedParser,
                baseRegistry,
                baseModes,
                Clock.systemUTC(),
                disabledControl,
                SchemaMetadata.EMPTY,
                EvaluationMetrics.NOOP);
        disabledProxy = new SmartDataSourceProxy(rawDataSource, disabledEngine);
    }

    /** Raw JDBC baseline without {@code db-optz} proxy wrapping. */
    @Benchmark
    public boolean rawPreparedStatementBaseline() throws Exception {
        try (Connection conn = rawDataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(SAMPLE_SQL)) {
            ps.setLong(1, 1L);
            ps.setLong(2, 42L);
            ps.setString(3, "PAID");
            return ps.execute();
        }
    }

    /** Warm Caffeine AST cache lookup latency. */
    @Benchmark
    public SqlStatementInfo parseCacheHit() {
        return cachedParser.parse(SAMPLE_SQL);
    }

    /** Cold JSqlParser parse latency on a cache miss for a realistic join query. */
    @Benchmark
    public SqlStatementInfo parseCacheMiss() {
        return missParser.parse(
                "SELECT u.id, u.email, o.total FROM users u JOIN orders o ON o.user_id = u.id "
                        + "WHERE u.id = " + (++missCounter)
                        + " AND o.status = ? ORDER BY o.created_at DESC LIMIT 20");
    }

    /** Baseline rule evaluation on a cached AST with empty schema metadata. */
    @Benchmark
    public Outcome evaluateFullRulePackCached() {
        return engine.evaluate(SAMPLE_SQL);
    }

    /** Full production stack: populated SchemaMetadata + SaaS + AI + Fintech packs + non-empty overrides + Micrometer. */
    @Benchmark
    public Outcome evaluateAllPacksWithPopulatedSchema() {
        return fullPacksWithSchemaEngine.evaluate(SAMPLE_SQL);
    }

    /** 8-thread contention benchmark on cached evaluation + Micrometer metrics + memoized schema. */
    @Benchmark
    @Threads(8)
    public Outcome evaluateAllPacksConcurrent8Threads() {
        return fullPacksWithSchemaEngine.evaluate(SAMPLE_SQL);
    }

    /** End-to-end JDBC proxy PreparedStatement lifecycle with full rule evaluation. */
    @Benchmark
    public boolean proxyPreparedStatementExecute() throws Exception {
        try (Connection conn = proxy.getConnection();
                PreparedStatement ps = conn.prepareStatement(SAMPLE_SQL)) {
            ps.setLong(1, 1L);
            ps.setLong(2, 42L);
            ps.setString(3, "PAID");
            return ps.execute();
        }
    }

    /** End-to-end JDBC proxy with active TxMonitor, FindingPublisher, Micrometer, and all 3 packs. */
    @Benchmark
    public boolean proxyFullTelemetryExecute() throws Exception {
        try (Connection conn = fullTelemetryProxy.getConnection();
                PreparedStatement ps = conn.prepareStatement(SAMPLE_SQL)) {
            ps.setLong(1, 1L);
            ps.setLong(2, 42L);
            ps.setString(3, "PAID");
            return ps.execute();
        }
    }

    /** Bulk JDBC PreparedStatement batch workload (100 rows addBatch + executeBatch). */
    @Benchmark
    public int[] proxyAddBatch100Rows() throws Exception {
        try (Connection conn = fullTelemetryProxy.getConnection();
                PreparedStatement ps = conn.prepareStatement(BATCH_INSERT_SQL)) {
            for (int i = 0; i < 100; i++) {
                ps.setLong(1, i);
                ps.setLong(2, 1L);
                ps.setLong(3, 42L);
                ps.setString(4, "PAID");
                ps.setLong(5, 1000L);
                ps.addBatch();
            }
            return ps.executeBatch();
        }
    }

    /** End-to-end JDBC proxy PreparedStatement lifecycle when emergency kill-switch is disabled. */
    @Benchmark
    public boolean runtimeKillSwitchDisabled() throws Exception {
        try (Connection conn = disabledProxy.getConnection();
                PreparedStatement ps = conn.prepareStatement(SAMPLE_SQL)) {
            ps.setLong(1, 1L);
            ps.setLong(2, 42L);
            ps.setString(3, "PAID");
            return ps.execute();
        }
    }

    private static SchemaMetadata buildSampleSchema() {
        TableMetadata users = new TableMetadata(
                "public", "users",
                Map.of(
                        "id", new ColumnMetadata("id", "bigint", false),
                        "tenant_id", new ColumnMetadata("tenant_id", "bigint", false),
                        "email", new ColumnMetadata("email", "text", false),
                        "cccd", new ColumnMetadata("cccd", "text", true, SemanticTagParser.parse("@dboptz:pii"))),
                List.of("id", "tenant_id", "email", "cccd"),
                List.of(
                        new IndexMetadata("users_pkey", "btree", List.of("id"), Set.of(), true, true),
                        new IndexMetadata("users_tenant_idx", "btree", List.of("tenant_id", "id"), Set.of(), false, false)),
                TableStatsMetadata.UNKNOWN,
                List.of(),
                List.of(),
                SemanticTagParser.parse("@dboptz:tenant-scoped(tenant_id)"));

        TableMetadata orders = new TableMetadata(
                "public", "orders",
                Map.of(
                        "id", new ColumnMetadata("id", "bigint", false),
                        "tenant_id", new ColumnMetadata("tenant_id", "bigint", false),
                        "user_id", new ColumnMetadata("user_id", "bigint", false),
                        "status", new ColumnMetadata("status", "text", false),
                        "total", new ColumnMetadata("total", "bigint", false),
                        "created_at", new ColumnMetadata("created_at", "timestamp", false)),
                List.of("id", "tenant_id", "user_id", "status", "total", "created_at"),
                List.of(
                        new IndexMetadata("orders_pkey", "btree", List.of("id"), Set.of(), true, true),
                        new IndexMetadata("orders_tenant_user_idx", "btree", List.of("tenant_id", "user_id"), Set.of(), false, false)),
                TableStatsMetadata.UNKNOWN,
                List.of(),
                List.of(),
                SemanticTagParser.parse("@dboptz:tenant-scoped(tenant_id)"));

        return (s, t) -> {
            if ("users".equalsIgnoreCase(t)) {
                return Optional.of(users);
            }
            if ("orders".equalsIgnoreCase(t)) {
                return Optional.of(orders);
            }
            return Optional.empty();
        };
    }

    private static DataSource stubDataSource() {
        ClassLoader cl = SqlOptzBenchmark.class.getClassLoader();
        int[] batchResult = new int[100];
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                cl, new Class<?>[] {PreparedStatement.class},
                (p, m, a) -> {
                    if (m.getReturnType() == boolean.class) {
                        return Boolean.TRUE;
                    }
                    if ("executeBatch".equals(m.getName())) {
                        return batchResult;
                    }
                    return null;
                });
        Connection conn = (Connection) Proxy.newProxyInstance(
                cl, new Class<?>[] {Connection.class},
                (p, m, a) -> {
                    if ("prepareStatement".equals(m.getName())) {
                        return ps;
                    }
                    if ("getAutoCommit".equals(m.getName())) {
                        return Boolean.TRUE;
                    }
                    return null;
                });
        return (DataSource) Proxy.newProxyInstance(
                cl, new Class<?>[] {DataSource.class},
                (p, m, a) -> "getConnection".equals(m.getName()) ? conn : null);
    }
}
