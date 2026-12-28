package io.github.wadiobao.sqloptz.metrics;

import io.github.wadiobao.sqloptz.api.EvaluationMetrics;
import io.github.wadiobao.sqloptz.api.Finding;
import io.github.wadiobao.sqloptz.api.ParseStatus;
import io.github.wadiobao.sqloptz.api.SqlGuardListener;
import io.github.wadiobao.sqloptz.api.explain.ExplainMetrics;
import io.github.wadiobao.sqloptz.api.parse.SqlStatementParser;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Micrometer instrumentation adapter for {@code sql-optz}.
 *
 * <p>Lives in its own {@code sql-optz-micrometer} module so {@code sql-optz-core} remains free of
 * telemetry dependencies and alternative backends (such as OpenTelemetry) can implement the same
 * pure-JDK interfaces ({@link SqlGuardListener}, {@link ExplainMetrics}, {@link EvaluationMetrics}).
 *
 * <p>All hot-path counters are pre-registered or cached in bounded maps to avoid per-event
 * {@code Counter.Builder} allocations and registry lookups.
 *
 * @since 0.1.0
 */
public final class MicrometerSqlOptzMetrics implements SqlGuardListener, ExplainMetrics, EvaluationMetrics {

    private static final int MAX_FINDING_COUNTERS = 512;

    private final MeterRegistry registry;
    private final Counter allowedCounter;
    private final Counter blockedCounter;
    private final Counter bypassKillSwitchCounter;
    private final Counter bypassAllCounter;
    private final Counter bypassRuleCounter;
    private final Counter bypassOtherCounter;
    private final Map<ParseStatus, Counter> parseFailureCounters = new EnumMap<>(ParseStatus.class);
    private final Map<Result, Counter> explainCounters = new EnumMap<>(Result.class);
    private final ConcurrentHashMap<String, Counter> findingCounters = new ConcurrentHashMap<>();

    /**
     * Creates a metrics collector bound to the given {@link MeterRegistry}.
     *
     * @param registry Micrometer registry; never {@code null}
     */
    public MicrometerSqlOptzMetrics(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.allowedCounter = Counter.builder("sqloptz.evaluations.total")
                .description("Total SQL statements evaluated by sql-optz")
                .tag("outcome", "allowed")
                .register(registry);
        this.blockedCounter = Counter.builder("sqloptz.evaluations.total")
                .description("Total SQL statements evaluated by sql-optz")
                .tag("outcome", "blocked")
                .register(registry);
        this.bypassKillSwitchCounter = registerBypass("kill_switch");
        this.bypassAllCounter = registerBypass("all");
        this.bypassRuleCounter = registerBypass("rule");
        this.bypassOtherCounter = registerBypass("other");

        for (ParseStatus status : ParseStatus.values()) {
            if (status != ParseStatus.OK) {
                parseFailureCounters.put(status, Counter.builder("sqloptz.parser.failures.total")
                        .description("Total statements that failed SQL parsing or analysis")
                        .tag("status", status.name().toLowerCase(Locale.ROOT))
                        .register(registry));
            }
        }
        for (Result result : Result.values()) {
            explainCounters.put(result, Counter.builder("sqloptz.explain.total")
                    .description("Total async EXPLAIN lifecycle events")
                    .tag("result", result.name().toLowerCase(Locale.ROOT))
                    .register(registry));
        }
    }

    private Counter registerBypass(String scope) {
        return Counter.builder("sqloptz.bypass.total")
                .description("Total SQL evaluations affected by programmatic bypass or runtime kill-switch")
                .tag("scope", scope)
                .register(registry);
    }

    @Override
    public void recordEvaluation(boolean allowed) {
        if (allowed) {
            allowedCounter.increment();
        } else {
            blockedCounter.increment();
        }
    }

    @Override
    public void recordParseFailure(ParseStatus status) {
        Objects.requireNonNull(status, "status");
        Counter counter = parseFailureCounters.get(status);
        if (counter != null) {
            counter.increment();
        }
    }

    @Override
    public void recordBypass(String scope) {
        Objects.requireNonNull(scope, "scope");
        switch (scope) {
            case "kill_switch" -> bypassKillSwitchCounter.increment();
            case "all" -> bypassAllCounter.increment();
            case "rule" -> bypassRuleCounter.increment();
            default -> {
                String lower = scope.toLowerCase(Locale.ROOT);
                switch (lower) {
                    case "kill_switch" -> bypassKillSwitchCounter.increment();
                    case "all" -> bypassAllCounter.increment();
                    case "rule" -> bypassRuleCounter.increment();
                    default -> bypassOtherCounter.increment();
                }
            }
        }
    }

    @Override
    public void onFinding(Finding finding) {
        Objects.requireNonNull(finding, "finding");
        String key = finding.ruleId() + ':' + finding.severity().name() + ':' + finding.mode().name();
        Counter counter = findingCounters.get(key);
        if (counter == null) {
            if (findingCounters.size() < MAX_FINDING_COUNTERS) {
                counter = findingCounters.computeIfAbsent(key, k -> Counter.builder("sqloptz.findings.total")
                        .description("Total findings emitted by sql-optz rules and explain analyzer")
                        .tag("rule", finding.ruleId())
                        .tag("severity", finding.severity().name())
                        .tag("mode", finding.mode().name())
                        .register(registry));
            } else {
                counter = Counter.builder("sqloptz.findings.total")
                        .description("Total findings emitted by sql-optz rules and explain analyzer")
                        .tag("rule", "other")
                        .tag("severity", finding.severity().name())
                        .tag("mode", finding.mode().name())
                        .register(registry);
            }
        }
        counter.increment();
    }

    @Override
    public void record(Result result) {
        Objects.requireNonNull(result, "result");
        Counter counter = explainCounters.get(result);
        if (counter != null) {
            counter.increment();
        }
    }

    /**
     * Binds {@link SqlStatementParser} cache hit, miss, and eviction counters to the registry.
     *
     * @param parser parser whose cache stats should be exported; never {@code null}
     */
    public void bindParserCache(SqlStatementParser parser) {
        Objects.requireNonNull(parser, "parser");
        FunctionCounter.builder("sqloptz.parser.cache.hits", parser, p -> p.cacheStats().hitCount())
                .description("Total SQL parser cache hits")
                .register(registry);
        FunctionCounter.builder("sqloptz.parser.cache.misses", parser, p -> p.cacheStats().missCount())
                .description("Total SQL parser cache misses")
                .register(registry);
        FunctionCounter.builder("sqloptz.parser.cache.evictions", parser, p -> p.cacheStats().evictionCount())
                .description("Total SQL parser cache evictions")
                .register(registry);
    }
}
