package io.github.wadiobao.dboptz.kernel.api;

/**
 * Lightweight callback for recording asynchronous query-plan ({@code EXPLAIN}) analysis outcomes
 * across relational SQL and document databases without coupling adapters to a specific metrics
 * library.
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface ExplainMetrics {

    /** Shared no-op implementation. */
    ExplainMetrics NOOP = result -> {
    };

    /** Outcome of an async explain submission or execution. */
    enum Result {
        SUBMITTED,
        DROPPED_DEDUPE,
        DROPPED_SAMPLE,
        DROPPED_RATE_LIMIT,
        DROPPED_BUSY,
        SKIPPED_PARAMETERIZED,
        SEQ_SCAN,
        HIGH_COST_SORT,
        NESTED_LOOP_HIGH_ROWS,
        INEFFICIENT_INDEX_FILTER,
        STALE_STATS,
        DISK_SPILL_RISK,
        COVERING_INDEX_OPPORTUNITY,
        COLLSCAN,
        IN_MEMORY_SORT,
        MONGO_ESR_VIOLATION,
        MONGO_UNCOVERED_ID,
        OK,
        ERROR
    }

    /** Records a single async explain lifecycle event. */
    void record(Result result);
}
