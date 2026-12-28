package io.github.wadiobao.sqloptz.api.cache;

import java.util.function.Function;

/**
 * Minimal cache abstraction isolating {@code sql-optz} from concrete caching libraries (such as
 * Caffeine) so callers can swap cache implementations without touching engine or proxy code.
 *
 * <p>Implementations must be thread-safe.
 *
 * @param <K> key type
 * @param <V> value type
 * @since 0.4.0
 */
public interface SqlOptzCache<K, V> {

    /**
     * Returns the value associated with {@code key} if present, or {@code null} without triggering
     * a load.
     *
     * @param key lookup key; never {@code null}
     * @return cached value or {@code null}
     */
    V getIfPresent(K key);

    /**
     * Returns the cached value for {@code key}, computing and caching it atomically via
     * {@code loader} on a miss so concurrent callers for the same key avoid redundant computation.
     *
     * @param key    lookup key; never {@code null}
     * @param loader mapping function invoked on cache miss; never {@code null}
     * @return cached or newly loaded value
     */
    V get(K key, Function<? super K, ? extends V> loader);

    /**
     * Stores {@code value} under {@code key}, replacing any previous mapping.
     *
     * @param key   cache key; never {@code null}
     * @param value cache value; never {@code null}
     */
    void put(K key, V value);

    /**
     * Associates {@code value} with {@code key} only if no mapping currently exists.
     *
     * @param key   cache key; never {@code null}
     * @param value cache value; never {@code null}
     * @return {@code true} if the entry was inserted (was previously absent), {@code false} otherwise
     */
    boolean putIfAbsent(K key, V value);

    /**
     * Removes the cached entry for {@code key}, if present.
     *
     * @param key cache key; never {@code null}
     */
    void invalidate(K key);

    /** Removes all entries from the cache. */
    void invalidateAll();

    /**
     * Returns a point-in-time statistics snapshot for observability and Actuator endpoints.
     *
     * @return non-null statistics snapshot
     */
    default CacheStatsSnapshot stats() {
        return CacheStatsSnapshot.EMPTY;
    }

    /** Performs any pending maintenance work (primarily used by deterministic tests). */
    default void cleanUp() {
    }
}
