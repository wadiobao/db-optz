package io.github.wadiobao.dboptz.bench;

import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.sql.engine.Outcome;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import io.github.wadiobao.dboptz.jdbc.proxy.SmartDataSourceProxy;
import io.github.wadiobao.dboptz.sql.rule.RulePresets;
import io.github.wadiobao.dboptz.pack.fintech.rule.LedgerAppendOnlyRule;
import io.github.wadiobao.dboptz.pack.fintech.rule.PiiColumnAccessRule;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import org.openjdk.jmh.annotations.Warmup;

/**
 * JMH microbenchmarks measuring per-statement average and percentile latency (p50/p95/p99)
 * of {@code sql-optz} against a raw JDBC PreparedStatement baseline.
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
                    + "WHERE u.id = ? AND o.status = ? ORDER BY o.created_at DESC LIMIT 20 OFFSET 0";

    private DataSource rawDataSource;
    private CachingSqlParser cachedParser;
    private CachingSqlParser missParser;
    private RuleEngine engine;
    private SmartDataSourceProxy proxy;
    private SmartDataSourceProxy disabledProxy;
    private long missCounter;

    /** Initializes parsers, full rule pack engine, raw baseline, and proxied DataSources. */
    @Setup
    public void setup() {
        rawDataSource = stubDataSource();
        cachedParser = CachingSqlParser.create(ParserConfig.defaults());
        cachedParser.parse(SAMPLE_SQL); // warm cache

        // Small cache ensures each unique SQL triggers a genuine JSqlParser parse without
        // measuring Caffeine builder allocation inside the benchmark loop.
        missParser = CachingSqlParser.create(new ParserConfig(
                100_000, Duration.ofSeconds(2), 1, Duration.ofSeconds(1)));

        List<SqlRule> rules = new ArrayList<>(RulePresets.allRecommended());
        rules.add(LedgerAppendOnlyRule.of("ledger_entries"));
        rules.add(PiiColumnAccessRule.advisory());

        RuleRegistry registry = new RuleRegistry(rules);
        ModeResolver modeResolver = new ModeResolver(Mode.ENFORCE, Map.of());

        engine = new RuleEngine(
                cachedParser,
                registry,
                modeResolver,
                Clock.systemUTC(),
                RuntimeControl.defaultControl(false),
                SchemaMetadata.EMPTY,
                EvaluationMetrics.NOOP);
        proxy = new SmartDataSourceProxy(rawDataSource, engine);

        RuntimeControl disabledControl = new RuntimeControl(false, false);
        RuleEngine disabledEngine = new RuleEngine(
                cachedParser,
                registry,
                modeResolver,
                Clock.systemUTC(),
                disabledControl,
                SchemaMetadata.EMPTY,
                EvaluationMetrics.NOOP);
        disabledProxy = new SmartDataSourceProxy(rawDataSource, disabledEngine);
    }

    /** Raw JDBC baseline without {@code sql-optz} proxy wrapping. */
    @Benchmark
    public boolean rawPreparedStatementBaseline() throws Exception {
        try (Connection conn = rawDataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(SAMPLE_SQL)) {
            ps.setLong(1, 42L);
            ps.setString(2, "PAID");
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

    /** Full rule-pack evaluation (all recommended + fintech rules) on a cached AST. */
    @Benchmark
    public Outcome evaluateFullRulePackCached() {
        return engine.evaluate(SAMPLE_SQL);
    }

    /** End-to-end JDBC proxy PreparedStatement lifecycle with full rule evaluation. */
    @Benchmark
    public boolean proxyPreparedStatementExecute() throws Exception {
        try (Connection conn = proxy.getConnection();
                PreparedStatement ps = conn.prepareStatement(SAMPLE_SQL)) {
            ps.setLong(1, 42L);
            ps.setString(2, "PAID");
            return ps.execute();
        }
    }

    /** End-to-end JDBC proxy PreparedStatement lifecycle when emergency kill-switch is disabled. */
    @Benchmark
    public boolean runtimeKillSwitchDisabled() throws Exception {
        try (Connection conn = disabledProxy.getConnection();
                PreparedStatement ps = conn.prepareStatement(SAMPLE_SQL)) {
            ps.setLong(1, 42L);
            ps.setString(2, "PAID");
            return ps.execute();
        }
    }

    private static DataSource stubDataSource() {
        ClassLoader cl = SqlOptzBenchmark.class.getClassLoader();
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                cl, new Class<?>[] {PreparedStatement.class},
                (p, m, a) -> m.getReturnType() == boolean.class ? Boolean.TRUE : null);
        Connection conn = (Connection) Proxy.newProxyInstance(
                cl, new Class<?>[] {Connection.class},
                (p, m, a) -> "prepareStatement".equals(m.getName()) ? ps : null);
        return (DataSource) Proxy.newProxyInstance(
                cl, new Class<?>[] {DataSource.class},
                (p, m, a) -> "getConnection".equals(m.getName()) ? conn : null);
    }
}
