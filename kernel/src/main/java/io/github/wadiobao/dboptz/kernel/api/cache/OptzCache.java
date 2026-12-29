package io.github.wadiobao.dboptz.kernel.api.cache;

import java.util.function.Function;

/**
 * Minimal cache abstraction isolating {@code db-optz} from concrete caching libraries (such as
 * Caffeine) so callers can swap cache implementations without touching engine or proxy code.
 *
 * <p>Implementations must be thread-safe.
 *
 * @param <K> key type
 * @param <V> value type
 * @since 0.4.0
 */
public interface OptzCache<K, V> {

    /** Returns the value associated with {@code key} if present, or {@code null} without loading. */
    V getIfPresent(K key);

    /** Returns the cached value for {@code key}, computing and caching it atomically on a miss. */
    V get(K key, Function<? super K, ? extends V> loader);

    /** Stores {@code value} under {@code key}, replacing any previous mapping. */
    void put(K key, V value);

    /** Associates {@code value} with {@code key} only if no mapping currently exists. */
    boolean putIfAbsent(K key, V value);

    /** Removes the cached entry for {@code key}, if present. */
    void invalidate(K key);

    /** Removes all entries from the cache. */
    void invalidateAll();

    /** Returns a point-in-time statistics snapshot for observability and Actuator endpoints. */
    default CacheStatsSnapshot stats() {
        return CacheStatsSnapshot.EMPTY;
    }

    /** Performs any pending maintenance work (primarily used by deterministic tests). */
    default void cleanUp() {
    }
}
