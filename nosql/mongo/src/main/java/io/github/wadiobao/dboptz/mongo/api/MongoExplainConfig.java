package io.github.wadiobao.dboptz.mongo.api;

import java.time.Duration;
import java.util.Objects;

/**
 * Configuration for asynchronous {@code QUERY_PLANNER} MongoDB explain analysis
 * ({@code MONGO_LINT_COLLSCAN} and {@code MONGO_LINT_IN_MEMORY_SORT}).
 *
 * <p>Uses a 5-gate backpressure funnel (shape dedupe cache, probabilistic sampling, lock-free CAS
 * per-minute rate limit, concurrency semaphore, and bounded daemon pool) so production workloads
 * are never impacted by background explain calls.
 *
 * @since 0.5.0
 */
public record MongoExplainConfig(
        boolean enabled,
        double sampleRate,
        int maxPerMinute,
        int maxConcurrent,
        int queueCapacity,
        Duration maxTime,
        Duration dedupeTtl,
        long dedupeMaxEntries) {

    /** Safe disabled default. */
    public static final MongoExplainConfig DISABLED = new MongoExplainConfig(
            false, 0.1, 60, 2, 256, Duration.ofMillis(500), Duration.ofMinutes(5), 2_000L);

    public MongoExplainConfig {
        if (sampleRate < 0.0 || sampleRate > 1.0) {
            throw new IllegalArgumentException("sampleRate must be within [0.0, 1.0]");
        }
        if (maxPerMinute < 1) {
            throw new IllegalArgumentException("maxPerMinute must be >= 1");
        }
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("maxConcurrent must be >= 1");
        }
        if (queueCapacity < 1) {
            throw new IllegalArgumentException("queueCapacity must be >= 1");
        }
        Objects.requireNonNull(maxTime, "maxTime");
        if (maxTime.isZero() || maxTime.isNegative()) {
            throw new IllegalArgumentException("maxTime must be positive");
        }
        Objects.requireNonNull(dedupeTtl, "dedupeTtl");
        if (dedupeTtl.isNegative()) {
            throw new IllegalArgumentException("dedupeTtl must not be negative");
        }
        if (dedupeMaxEntries < 1) {
            throw new IllegalArgumentException("dedupeMaxEntries must be >= 1");
        }
    }
}
