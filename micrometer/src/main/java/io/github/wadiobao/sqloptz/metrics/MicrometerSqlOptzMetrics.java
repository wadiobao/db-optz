package io.github.wadiobao.sqloptz.metrics;

import io.github.wadiobao.sqloptz.api.EvaluationMetrics;
import io.github.wadiobao.sqloptz.api.Finding;
import io.github.wadiobao.sqloptz.api.Mode;
import io.github.wadiobao.sqloptz.api.ParseStatus;
import io.github.wadiobao.sqloptz.api.Severity;
import io.github.wadiobao.sqloptz.api.SqlGuardListener;
import io.github.wadiobao.sqloptz.api.cache.CacheStatsSnapshot;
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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Micrometer instrumentation adapter for {@code sql-optz}.
 *
 * <p>All hot-path counters—including the bounded overflow fallback matrix ({@code rule="other"})—
 * are pre-registered or indexed in lock-free arrays keyed by {@code ruleId}, ensuring zero
 * string-concatenation allocations and zero {@link MeterRegistry} monitor contention on steady-state
 * and overflow finding traffic.
 *
 * @since 0.1.0
 */
public final class MicrometerSqlOptzMetrics implements SqlGuardListener, ExplainMetrics, EvaluationMetrics {

    private static final int MAX_FINDING_RULE_SLOTS = 128;
    private static final int SEVERITY_COUNT = Severity.values().length;
    private static final int MODE_COUNT = Mode.values().length;
    private static final int MATRIX_SIZE = SEVERITY_COUNT * MODE_COUNT;

    private final MeterRegistry registry;
    private final Counter allowedCounter;
    private final Counter blockedCounter;
    private final Counter bypassKillSwitchCounter;
    private final Counter bypassAllCounter;
    private final Counter bypassRuleCounter;
    private final Counter bypassOtherCounter;
    private final Map<ParseStatus, Counter> parseFailureCounters = new EnumMap<>(ParseStatus.class);
    private final Map<Result, Counter> explainCounters = new EnumMap<>(Result.class);
    private final ConcurrentHashMap<String, Counter[]> findingCountersByRule = new ConcurrentHashMap<>();
    private final AtomicInteger registeredRuleSlots = new AtomicInteger();
    private final Counter[] otherFindingCounters = new Counter[MATRIX_SIZE];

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
        for (Severity sev : Severity.values()) {
            for (Mode mode : Mode.values()) {
                otherFindingCounters[matrixIndex(sev, mode)] = Counter.builder("sqloptz.findings.total")
                        .description("Total findings emitted by sql-optz rules and explain analyzer")
                        .tag("rule", "other")
                        .tag("severity", sev.name())
                        .tag("mode", mode.name())
                        .register(registry);
            }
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
        int idx = matrixIndex(finding.severity(), finding.mode());
        String ruleId = finding.ruleId();
        Counter[] slot = findingCountersByRule.get(ruleId);
        if (slot == null) {
            slot = tryAllocateRuleSlot(ruleId);
        }
        if (slot == null) {
            otherFindingCounters[idx].increment();
            return;
        }
        Counter counter = slot[idx];
        if (counter == null) {
            synchronized (slot) {
                counter = slot[idx];
                if (counter == null) {
                    counter = Counter.builder("sqloptz.findings.total")
                            .description("Total findings emitted by sql-optz rules and explain analyzer")
                            .tag("rule", ruleId)
                            .tag("severity", finding.severity().name())
                            .tag("mode", finding.mode().name())
                            .register(registry);
                    slot[idx] = counter;
                }
            }
        }
        counter.increment();
    }

    private Counter[] tryAllocateRuleSlot(String ruleId) {
        Counter[] existing = findingCountersByRule.get(ruleId);
        if (existing != null) {
            return existing;
        }
        while (true) {
            int current = registeredRuleSlots.get();
            if (current >= MAX_FINDING_RULE_SLOTS) {
                return null;
            }
            if (registeredRuleSlots.compareAndSet(current, current + 1)) {
                Counter[] fresh = new Counter[MATRIX_SIZE];
                Counter[] prev = findingCountersByRule.putIfAbsent(ruleId, fresh);
                if (prev != null) {
                    registeredRuleSlots.decrementAndGet();
                    return prev;
                }
                return fresh;
            }
        }
    }

    private static int matrixIndex(Severity severity, Mode mode) {
        return severity.ordinal() * MODE_COUNT + mode.ordinal();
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
