package io.github.wadiobao.dboptz.kernel.api.cache;

/**
 * Pure-JDK provider of {@link CacheStatsSnapshot} so telemetry adapters (such as
 * {@code db-optz-micrometer}) can scrape parser or metadata cache metrics without depending on
 * SQL-specific modules.
 *
 * @since 0.5.0
 */
@FunctionalInterface
public interface CacheStatsProvider {

    /** Returns a point-in-time snapshot of cache statistics; never {@code null}. */
    CacheStatsSnapshot cacheStats();
}
