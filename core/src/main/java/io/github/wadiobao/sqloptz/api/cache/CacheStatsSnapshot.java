package io.github.wadiobao.sqloptz.api.cache;

/**
 * Pure-JDK snapshot of cache statistics, preventing third-party cache types (such as Caffeine's
 * {@code CacheStats}) from leaking across {@code sql-optz} public API and module boundaries.
 *
 * @param hitCount      number of cache lookups that returned a cached value
 * @param missCount     number of cache lookups that missed
 * @param loadCount     number of times the loader computed a value
 * @param evictionCount number of entries evicted due to size, weight, or expiration
 * @since 0.4.0
 */
public record CacheStatsSnapshot(
        long hitCount,
        long missCount,
        long loadCount,
        long evictionCount) {

    /** Empty statistics snapshot used when stats recording is disabled or unsupported. */
    public static final CacheStatsSnapshot EMPTY = new CacheStatsSnapshot(0L, 0L, 0L, 0L);

    /**
     * Returns total lookup requests ({@code hitCount + missCount}).
     *
     * @return non-negative request count
     */
    public long requestCount() {
        return hitCount + missCount;
    }

    /**
     * Returns the ratio of hits to total requests, or {@code 1.0} when no requests have occurred.
     *
     * @return hit rate in {@code [0.0, 1.0]}
     */
    public double hitRate() {
        long total = requestCount();
        return total == 0L ? 1.0 : (double) hitCount / total;
    }
}
