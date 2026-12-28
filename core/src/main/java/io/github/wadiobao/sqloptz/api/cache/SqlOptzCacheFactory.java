package io.github.wadiobao.sqloptz.api.cache;

import io.github.wadiobao.sqloptz.internal.cache.CaffeineSqlOptzCache;
import java.time.Duration;
import java.util.function.ToIntFunction;

/**
 * Factory SPI for creating bounded {@link SqlOptzCache} instances.
 *
 * <p>Uses Caffeine by default via {@link #defaultFactory()} to retain W-TinyLFU eviction and
 * sub-microsecond hot-path reads while keeping Caffeine completely hidden behind this SPI.
 *
 * @since 0.4.0
 */
public interface SqlOptzCacheFactory {

    /**
     * Creates a count-bounded cache whose entries expire after write.
     *
     * @param maxSize          maximum number of entries; must be positive
     * @param expireAfterWrite entry lifetime after write; never {@code null}
     * @param recordStats      whether hit/miss/eviction statistics should be tracked
     * @param <K>              key type
     * @param <V>              value type
     * @return bounded cache instance; never {@code null}
     */
    <K, V> SqlOptzCache<K, V> createSizeBounded(long maxSize, Duration expireAfterWrite, boolean recordStats);

    /**
     * Creates a weight-bounded cache (used for SQL statement caching to prevent RAM exhaustion
     * from very large SQL strings) whose entries expire after access.
     *
     * @param maxWeight         maximum total weight across cached entries; must be positive
     * @param keyWeigher        computes a positive integer weight from each key; never {@code null}
     * @param expireAfterAccess idle expiration duration; never {@code null}
     * @param recordStats       whether hit/miss/eviction statistics should be tracked
     * @param <K>               key type
     * @param <V>               value type
     * @return bounded cache instance; never {@code null}
     */
    <K, V> SqlOptzCache<K, V> createWeightBounded(
            long maxWeight,
            ToIntFunction<K> keyWeigher,
            Duration expireAfterAccess,
            boolean recordStats);

    /**
     * Returns the built-in default cache factory backed by Caffeine.
     *
     * @return default {@link SqlOptzCacheFactory}; never {@code null}
     */
    static SqlOptzCacheFactory defaultFactory() {
        return CaffeineSqlOptzCache.DEFAULT_FACTORY;
    }
}
