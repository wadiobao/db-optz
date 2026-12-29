package io.github.wadiobao.dboptz.kernel.api.cache;

import io.github.wadiobao.dboptz.kernel.internal.cache.CaffeineOptzCache;
import java.time.Duration;
import java.util.function.ToIntFunction;

/**
 * Factory SPI for creating bounded {@link OptzCache} instances.
 *
 * <p>Uses Caffeine by default via {@link #defaultFactory()} to retain W-TinyLFU eviction and
 * sub-microsecond hot-path reads while keeping Caffeine completely hidden behind this SPI.
 *
 * @since 0.4.0
 */
public interface OptzCacheFactory {

    /** Creates a count-bounded cache whose entries expire after write. */
    <K, V> OptzCache<K, V> createSizeBounded(long maxSize, Duration expireAfterWrite, boolean recordStats);

    /** Creates a weight-bounded cache whose entries expire after access. */
    <K, V> OptzCache<K, V> createWeightBounded(
            long maxWeight,
            ToIntFunction<K> keyWeigher,
            Duration expireAfterAccess,
            boolean recordStats);

    /** Returns the built-in default cache factory backed by Caffeine. */
    static OptzCacheFactory defaultFactory() {
        return CaffeineOptzCache.DEFAULT_FACTORY;
    }
}
