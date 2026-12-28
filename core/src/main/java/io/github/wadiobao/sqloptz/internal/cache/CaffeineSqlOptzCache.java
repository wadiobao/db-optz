package io.github.wadiobao.sqloptz.internal.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import io.github.wadiobao.sqloptz.api.cache.CacheStatsSnapshot;
import io.github.wadiobao.sqloptz.api.cache.SqlOptzCache;
import io.github.wadiobao.sqloptz.api.cache.SqlOptzCacheFactory;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.ToIntFunction;

/**
 * Caffeine-backed {@link SqlOptzCache} adapter — the single internal point in the repository that
 * imports {@code com.github.benmanes.caffeine.*}.
 *
 * @param <K> key type
 * @param <V> value type
 */
public final class CaffeineSqlOptzCache<K, V> implements SqlOptzCache<K, V> {

    /** Shared stateless factory using Caffeine with the system clock. */
    public static final SqlOptzCacheFactory DEFAULT_FACTORY = new Factory(Ticker.systemTicker(), null);

    private final Cache<K, V> delegate;

    private CaffeineSqlOptzCache(Cache<K, V> delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    /** Creates a custom Caffeine factory with controllable ticker and executor (for tests). */
    public static SqlOptzCacheFactory factory(Ticker ticker, Executor executor) {
        return new Factory(Objects.requireNonNull(ticker, "ticker"), executor);
    }

    @Override
    public V getIfPresent(K key) {
        return delegate.getIfPresent(key);
    }

    @Override
    public V get(K key, Function<? super K, ? extends V> loader) {
        return delegate.get(key, loader);
    }

    @Override
    public void put(K key, V value) {
        delegate.put(key, value);
    }

    @Override
    public boolean putIfAbsent(K key, V value) {
        return delegate.asMap().putIfAbsent(key, value) == null;
    }

    @Override
    public void invalidate(K key) {
        delegate.invalidate(key);
    }

    @Override
    public void invalidateAll() {
        delegate.invalidateAll();
    }

    @Override
    public CacheStatsSnapshot stats() {
        CacheStats s = delegate.stats();
        return new CacheStatsSnapshot(s.hitCount(), s.missCount(), s.loadCount(), s.evictionCount());
    }

    @Override
    public void cleanUp() {
        delegate.cleanUp();
    }

    private static final class Factory implements SqlOptzCacheFactory {

        private final Ticker ticker;
        private final Executor executor;

        Factory(Ticker ticker, Executor executor) {
            this.ticker = ticker;
            this.executor = executor;
        }

        @Override
        public <K, V> SqlOptzCache<K, V> createSizeBounded(
                long maxSize, Duration expireAfterWrite, boolean recordStats) {
            if (maxSize <= 0) {
                throw new IllegalArgumentException("maxSize must be positive");
            }
            Objects.requireNonNull(expireAfterWrite, "expireAfterWrite");
            Caffeine<Object, Object> builder = Caffeine.newBuilder()
                    .maximumSize(maxSize)
                    .expireAfterWrite(expireAfterWrite)
                    .ticker(ticker);
            if (executor != null) {
                builder.executor(executor);
            }
            if (recordStats) {
                builder.recordStats();
            }
            return new CaffeineSqlOptzCache<>(builder.build());
        }

        @Override
        public <K, V> SqlOptzCache<K, V> createWeightBounded(
                long maxWeight,
                ToIntFunction<K> keyWeigher,
                Duration expireAfterAccess,
                boolean recordStats) {
            if (maxWeight <= 0) {
                throw new IllegalArgumentException("maxWeight must be positive");
            }
            Objects.requireNonNull(keyWeigher, "keyWeigher");
            Objects.requireNonNull(expireAfterAccess, "expireAfterAccess");
            Caffeine<K, V> builder = Caffeine.newBuilder()
                    .maximumWeight(maxWeight)
                    .weigher((K key, V value) -> Math.max(1, keyWeigher.applyAsInt(key)))
                    .expireAfterAccess(expireAfterAccess)
                    .ticker(ticker);
            if (executor != null) {
                builder.executor(executor);
            }
            if (recordStats) {
                builder.recordStats();
            }
            return new CaffeineSqlOptzCache<>(builder.build());
        }
    }
}
