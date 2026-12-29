package io.github.wadiobao.dboptz.sql.api.explain;

import java.time.Duration;
import java.util.Objects;

/**
 * Configuration for asynchronous {@code EXPLAIN (FORMAT JSON)} analysis.
 *
 * <p>All bounds exist to guarantee that explain analysis never adds load to PostgreSQL or blocks
 * application queries. {@code EXPLAIN ANALYZE} is never used.
 *
 * @param enabled                 master switch for async explain analysis
 * @param maxConcurrency          maximum number of concurrent {@code EXPLAIN} queries permitted
 * @param sampleRate              probability in {@code [0.0, 1.0]} that an eligible query is sampled
 * @param maxPerMinute            maximum number of {@code EXPLAIN} queries allowed per rolling minute
 * @param dedupeTtl               how long a statement fingerprint is suppressed after being explained
 * @param minRowsThreshold        minimum estimated {@code Plan Rows} required before flagging a
 *                                {@code Seq Scan} (avoids noise on small lookup tables)
 * @param statementTimeout        maximum time a single {@code EXPLAIN} command may run on PostgreSQL
 * @param highCostSortThreshold   minimum {@code Total Cost} required before flagging a {@code Sort} node
 * @param nestedLoopMinRows       minimum estimated rows required before flagging a {@code Nested Loop}
 * @param staleStatsDriftFactor   minimum multiplier between live tuples and planner estimate to flag stale stats
 * @since 0.1.0
 */
public record ExplainConfig(
        boolean enabled,
        int maxConcurrency,
        double sampleRate,
        int maxPerMinute,
        Duration dedupeTtl,
        long minRowsThreshold,
        Duration statementTimeout,
        double highCostSortThreshold,
        long nestedLoopMinRows,
        double staleStatsDriftFactor) {

    public static final double DEFAULT_HIGH_COST_SORT_THRESHOLD = 500.0;
    public static final long DEFAULT_NESTED_LOOP_MIN_ROWS = 10_000L;
    public static final double DEFAULT_STALE_STATS_DRIFT_FACTOR = 10.0;

    public ExplainConfig {
        if (maxConcurrency < 1) {
            throw new IllegalArgumentException("maxConcurrency must be >= 1");
        }
        if (Double.isNaN(sampleRate) || sampleRate < 0.0 || sampleRate > 1.0) {
            throw new IllegalArgumentException("sampleRate must be in [0.0, 1.0]");
        }
        if (maxPerMinute < 1) {
            throw new IllegalArgumentException("maxPerMinute must be >= 1");
        }
        Objects.requireNonNull(dedupeTtl, "dedupeTtl");
        if (dedupeTtl.isNegative()) {
            throw new IllegalArgumentException("dedupeTtl must not be negative");
        }
        if (minRowsThreshold < 0) {
            throw new IllegalArgumentException("minRowsThreshold must be >= 0");
        }
        Objects.requireNonNull(statementTimeout, "statementTimeout");
        if (statementTimeout.isNegative() || statementTimeout.isZero()) {
            throw new IllegalArgumentException("statementTimeout must be > 0");
        }
        if (Double.isNaN(highCostSortThreshold) || highCostSortThreshold < 0.0) {
            throw new IllegalArgumentException("highCostSortThreshold must be >= 0");
        }
        if (nestedLoopMinRows < 0) {
            throw new IllegalArgumentException("nestedLoopMinRows must be >= 0");
        }
        if (Double.isNaN(staleStatsDriftFactor) || staleStatsDriftFactor < 1.0) {
            throw new IllegalArgumentException("staleStatsDriftFactor must be >= 1.0");
        }
    }

    /** Backward-compatible 7-arg constructor (v0.1.0). */
    public ExplainConfig(
            boolean enabled,
            int maxConcurrency,
            double sampleRate,
            int maxPerMinute,
            Duration dedupeTtl,
            long minRowsThreshold,
            Duration statementTimeout) {
        this(enabled, maxConcurrency, sampleRate, maxPerMinute, dedupeTtl, minRowsThreshold, statementTimeout,
                DEFAULT_HIGH_COST_SORT_THRESHOLD, DEFAULT_NESTED_LOOP_MIN_ROWS, DEFAULT_STALE_STATS_DRIFT_FACTOR);
    }

    /**
     * Returns conservative defaults suitable for production workloads (disabled until opted in).
     */
    public static ExplainConfig defaults() {
        return new ExplainConfig(
                false,
                2,
                0.10,
                30,
                Duration.ofMinutes(10),
                1_000L,
                Duration.ofMillis(500),
                DEFAULT_HIGH_COST_SORT_THRESHOLD,
                DEFAULT_NESTED_LOOP_MIN_ROWS,
                DEFAULT_STALE_STATS_DRIFT_FACTOR);
    }
}
