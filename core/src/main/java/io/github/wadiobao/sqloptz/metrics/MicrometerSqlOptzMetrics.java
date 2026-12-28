package io.github.wadiobao.sqloptz.metrics;

import io.github.wadiobao.sqloptz.api.EvaluationMetrics;
import io.github.wadiobao.sqloptz.api.Finding;
import io.github.wadiobao.sqloptz.api.ParseStatus;
import io.github.wadiobao.sqloptz.api.SqlGuardListener;
import io.github.wadiobao.sqloptz.api.explain.ExplainMetrics;
import io.github.wadiobao.sqloptz.internal.parse.SqlParser;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Locale;
import java.util.Objects;

/**
 * Micrometer instrumentation for {@code sql-optz}.
 *
 * <p>Implements {@link SqlGuardListener}, {@link ExplainMetrics}, and {@link EvaluationMetrics},
 * and can bind {@link SqlParser} Caffeine cache statistics as function counters.
 *
 * <p>Requires {@code io.micrometer:micrometer-core} on the classpath.
 *
 * @since 0.1.0
 */
public final class MicrometerSqlOptzMetrics implements SqlGuardListener, ExplainMetrics, EvaluationMetrics {

    private final MeterRegistry registry;
    private final Counter allowedCounter;
    private final Counter blockedCounter;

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
        Counter.builder("sqloptz.parser.failures.total")
                .description("Total statements that failed SQL parsing or analysis")
                .tag("status", status.name().toLowerCase(Locale.ROOT))
                .register(registry)
                .increment();
    }

    @Override
    public void recordBypass(String scope) {
        Objects.requireNonNull(scope, "scope");
        Counter.builder("sqloptz.bypass.total")
                .description("Total SQL evaluations affected by programmatic bypass or runtime kill-switch")
                .tag("scope", scope.toLowerCase(Locale.ROOT))
                .register(registry)
                .increment();
    }

    @Override
    public void onFinding(Finding finding) {
        Objects.requireNonNull(finding, "finding");
        Counter.builder("sqloptz.findings.total")
                .description("Total findings emitted by sql-optz rules and explain analyzer")
                .tag("rule", finding.ruleId())
                .tag("severity", finding.severity().name())
                .tag("mode", finding.mode().name())
                .register(registry)
                .increment();
    }

    @Override
    public void record(Result result) {
        Objects.requireNonNull(result, "result");
        Counter.builder("sqloptz.explain.total")
                .description("Total async EXPLAIN lifecycle events")
                .tag("result", result.name().toLowerCase(Locale.ROOT))
                .register(registry)
                .increment();
    }

    /**
     * Binds {@link SqlParser} Caffeine cache hit, miss, and eviction counters to the registry.
     *
     * @param parser parser whose cache stats should be exported; never {@code null}
     */
    public void bindParserCache(SqlParser parser) {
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
