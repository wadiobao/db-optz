package io.github.wadiobao.dboptz.sql.api.metadata;

/**
 * Planner and activity statistics snapshot for a PostgreSQL table, populated from
 * {@code pg_catalog.pg_class.reltuples} and {@code pg_catalog.pg_stat_user_tables}.
 *
 * <p>Negative values ({@code -1}) indicate that the corresponding statistic is unavailable.
 *
 * @param estimatedRows   {@code pg_class.reltuples} planner row estimate, or {@code -1} if unknown
 * @param liveTuples      {@code pg_stat_user_tables.n_live_tup}, or {@code -1} if unknown
 * @param modsSinceAnalyze {@code pg_stat_user_tables.n_mod_since_analyze}, or {@code -1} if unknown
 * @since 0.3.0
 */
public record TableStatsMetadata(long estimatedRows, long liveTuples, long modsSinceAnalyze) {

    /** Shared unknown statistics instance. */
    public static final TableStatsMetadata UNKNOWN = new TableStatsMetadata(-1L, -1L, -1L);

    /** Returns the best available row count estimate, or {@code -1} if unknown. */
    public long bestRowEstimate() {
        if (estimatedRows >= 0L) {
            return estimatedRows;
        }
        return liveTuples;
    }
}
