package io.github.wadiobao.dboptz.metrics;

import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics;
import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.GuardListener;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.cache.CacheStatsProvider;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Engine-agnostic Micrometer instrumentation adapter for {@code db-optz}.
 *
 * <p>Depends strictly on {@code db-optz-kernel} so SQL and NoSQL adapters share identical
 * Prometheus/Micrometer metric names ({@code dboptz.*}), bounded rule-slot cardinality, and
 * lock-free hot-path increments.
 *
 * @since 0.1.0
 */
public final class MicrometerOptzMetrics implements GuardListener, ExplainMetrics, EvaluationMetrics {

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
    private final ConcurrentHashMap<String, AtomicReferenceArray<Counter>> findingCountersByRule =
            new ConcurrentHashMap<>();
    private final AtomicInteger registeredRuleSlots = new AtomicInteger();
    private final Counter[] otherFindingCounters = new Counter[MATRIX_SIZE];

    /**
     * Creates a metrics collector bound to the given {@link MeterRegistry}.
     *
     * @param registry Micrometer registry; never {@code null}
     */
    public MicrometerOptzMetrics(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.allowedCounter = Counter.builder("dboptz.evaluations.total")
                .description("Total database operations evaluated by db-optz")
                .tag("outcome", "allowed")
                .register(registry);
        this.blockedCounter = Counter.builder("dboptz.evaluations.total")
                .description("Total database operations evaluated by db-optz")
                .tag("outcome", "blocked")
                .register(registry);
        this.bypassKillSwitchCounter = registerBypass("kill_switch");
        this.bypassAllCounter = registerBypass("all");
        this.bypassRuleCounter = registerBypass("rule");
        this.bypassOtherCounter = registerBypass("other");

        for (ParseStatus status : ParseStatus.values()) {
            if (status != ParseStatus.OK) {
                parseFailureCounters.put(status, Counter.builder("dboptz.parser.failures.total")
                        .description("Total operations that failed parsing or analysis")
                        .tag("status", status.name().toLowerCase(Locale.ROOT))
                        .register(registry));
            }
        }
        for (Result result : Result.values()) {
            explainCounters.put(result, Counter.builder("dboptz.explain.total")
                    .description("Total async EXPLAIN lifecycle events")
                    .tag("result", result.name().toLowerCase(Locale.ROOT))
                    .register(registry));
        }
        for (Severity sev : Severity.values()) {
            for (Mode mode : Mode.values()) {
                otherFindingCounters[matrixIndex(sev, mode)] = Counter.builder("dboptz.findings.total")
                        .description("Total findings emitted by db-optz rules and explain analyzers")
                        .tag("rule", "other")
                        .tag("severity", sev.name())
                        .tag("mode", mode.name())
                        .register(registry);
            }
        }
    }

    private Counter registerBypass(String scope) {
        return Counter.builder("dboptz.bypass.total")
                .description("Total evaluations affected by programmatic bypass or runtime kill-switch")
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
        AtomicReferenceArray<Counter> slot = findingCountersByRule.get(ruleId);
        if (slot == null) {
            slot = tryAllocateRuleSlot(ruleId);
        }
        if (slot == null) {
            otherFindingCounters[idx].increment();
            return;
        }
        Counter counter = slot.getAcquire(idx);
        if (counter == null) {
            synchronized (slot) {
                counter = slot.getAcquire(idx);
                if (counter == null) {
                    counter = Counter.builder("dboptz.findings.total")
                            .description("Total findings emitted by db-optz rules and explain analyzers")
                            .tag("rule", ruleId)
                            .tag("severity", finding.severity().name())
                            .tag("mode", finding.mode().name())
                            .register(registry);
                    slot.setRelease(idx, counter);
                }
            }
        }
        counter.increment();
    }

    private AtomicReferenceArray<Counter> tryAllocateRuleSlot(String ruleId) {
        AtomicReferenceArray<Counter> existing = findingCountersByRule.get(ruleId);
        if (existing != null) {
            return existing;
        }
        while (true) {
            int current = registeredRuleSlots.get();
            if (current >= MAX_FINDING_RULE_SLOTS) {
                return null;
            }
            if (registeredRuleSlots.compareAndSet(current, current + 1)) {
                AtomicReferenceArray<Counter> fresh = new AtomicReferenceArray<>(MATRIX_SIZE);
                AtomicReferenceArray<Counter> prev = findingCountersByRule.putIfAbsent(ruleId, fresh);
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
     * Binds {@link CacheStatsProvider} hit, miss, and eviction counters to the registry.
     *
     * @param cacheProvider parser or metadata cache stats provider; never {@code null}
     */
    public void bindParserCache(CacheStatsProvider cacheProvider) {
        Objects.requireNonNull(cacheProvider, "cacheProvider");
        FunctionCounter.builder("dboptz.parser.cache.hits", cacheProvider, p -> p.cacheStats().hitCount())
                .description("Total parser cache hits")
                .register(registry);
        FunctionCounter.builder("dboptz.parser.cache.misses", cacheProvider, p -> p.cacheStats().missCount())
                .description("Total parser cache misses")
                .register(registry);
        FunctionCounter.builder("dboptz.parser.cache.evictions", cacheProvider, p -> p.cacheStats().evictionCount())
                .description("Total parser cache evictions")
                .register(registry);
    }
}
