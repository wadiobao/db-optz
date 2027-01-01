package io.github.wadiobao.dboptz.jdbc.metadata;

import io.github.wadiobao.dboptz.kernel.api.cache.CacheStatsProvider;
import io.github.wadiobao.dboptz.kernel.api.cache.CacheStatsSnapshot;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCache;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dialect-agnostic JDBC schema metadata extractor with stale-while-revalidate (SWR) caching,
 * non-blocking hot-path refresh, and a pinned store for {@code @dboptz:*} / {@code @sqloptz:*}
 * security-tagged tables.
 *
 * <p>Delegates vendor-specific catalog queries to a {@link MetadataDialect} SPI implementation
 * discovered via {@link MetadataDialectLoader} (for example {@code db-optz-dialect-postgres}).
 *
 * <p>On the JDBC proxy hot path, construct via {@link #nonBlocking(DataSource, Duration, long)} so
 * cache misses and TTL refreshes execute asynchronously on a dedicated background daemon thread
 * instead of acquiring a second pooled connection on the request thread (eliminating HikariCP
 * nested connection-pool starvation deadlocks).
 *
 * <p>Transient {@link SQLException} failures are never cached for the full TTL so metadata rules
 * recover immediately once database connectivity is restored.
 *
 * @since 0.1.0
 */
public final class JdbcMetadataExtractor implements SchemaMetadata, CacheStatsProvider, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcMetadataExtractor.class);

    /** Default cache TTL for schema metadata. */
    public static final Duration DEFAULT_CACHE_TTL = Duration.ofMinutes(5);

    /** Default maximum number of cached table entries. */
    public static final long DEFAULT_MAX_CACHE_SIZE = 1_000L;

    private static final int WARMUP_MAX_TABLES = 500;
    static final int DEFAULT_MAX_PINNED_TAGGED_ENTRIES = 2_000;
    static final Duration DEFAULT_FAILURE_BACKOFF = Duration.ofSeconds(5);
    private static final int MAX_FAILURE_BACKOFF_ENTRIES = 2_048;

    private final DataSource dataSource;
    private final MetadataDialect dialect;
    private final OptzCache<String, CacheEntry> cache;
    /**
     * Pinned store for {@code @dboptz:*} / {@code @sqloptz:*}-tagged tables so W-TinyLFU eviction
     * or {@code 4x cacheTtl} hard expiry never re-opens a fail-open window for tag-driven security guards.
     */
    private final ConcurrentHashMap<String, CacheEntry> pinnedTaggedEntries = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> failureBackoffUntilNanos = new ConcurrentHashMap<>();
    private final long refreshAfterNanos;
    private final long failureBackoffNanos;
    private final int maxPinnedTaggedEntries;
    private final boolean nonBlockingHotPath;
    private final Set<String> inFlightKeys;
    private final ExecutorService refreshExecutor;
    private final AtomicBoolean workMemLoaded = new AtomicBoolean(false);
    private volatile long cachedWorkMemBytes = -1L;

    private record CacheEntry(Optional<TableMetadata> value, long loadedAtNanos) {
    }

    /**
     * Creates a synchronous extractor using {@link #DEFAULT_CACHE_TTL},
     * {@link #DEFAULT_MAX_CACHE_SIZE}, and the default discovered {@link MetadataDialect}.
     */
    public JdbcMetadataExtractor(DataSource dataSource) {
        this(dataSource, DEFAULT_CACHE_TTL, DEFAULT_MAX_CACHE_SIZE, false,
                OptzCacheFactory.defaultFactory(), MetadataDialectLoader.defaultDialect());
    }

    /**
     * Creates a synchronous extractor with custom cache settings and default {@link MetadataDialect}.
     */
    public JdbcMetadataExtractor(DataSource dataSource, Duration cacheTtl, long maxCacheSize) {
        this(dataSource, cacheTtl, maxCacheSize, false,
                OptzCacheFactory.defaultFactory(), MetadataDialectLoader.defaultDialect());
    }

    /**
     * Creates a synchronous extractor with an explicit {@link MetadataDialect}.
     *
     * @since 0.5.0
     */
    public JdbcMetadataExtractor(
            DataSource dataSource,
            Duration cacheTtl,
            long maxCacheSize,
            MetadataDialect dialect) {
        this(dataSource, cacheTtl, maxCacheSize, false, OptzCacheFactory.defaultFactory(), dialect);
    }

    /** Creates a non-blocking extractor safe for JDBC proxy hot paths. */
    public static JdbcMetadataExtractor nonBlocking(DataSource dataSource, Duration cacheTtl, long maxCacheSize) {
        return new JdbcMetadataExtractor(
                dataSource, cacheTtl, maxCacheSize, true,
                OptzCacheFactory.defaultFactory(), MetadataDialectLoader.defaultDialect());
    }

    /**
     * Creates a non-blocking extractor using a custom {@link OptzCacheFactory}.
     *
     * @since 0.4.0
     */
    public static JdbcMetadataExtractor nonBlocking(
            DataSource dataSource,
            Duration cacheTtl,
            long maxCacheSize,
            OptzCacheFactory cacheFactory) {
        return nonBlocking(dataSource, cacheTtl, maxCacheSize, cacheFactory, MetadataDialectLoader.defaultDialect());
    }

    /**
     * Creates a non-blocking extractor using custom {@link OptzCacheFactory} and {@link MetadataDialect}.
     *
     * @since 0.5.0
     */
    public static JdbcMetadataExtractor nonBlocking(
            DataSource dataSource,
            Duration cacheTtl,
            long maxCacheSize,
            OptzCacheFactory cacheFactory,
            MetadataDialect dialect) {
        return new JdbcMetadataExtractor(
                dataSource, cacheTtl, maxCacheSize, true,
                cacheFactory == null ? OptzCacheFactory.defaultFactory() : cacheFactory,
                dialect == null ? MetadataDialectLoader.defaultDialect() : dialect);
    }

    private JdbcMetadataExtractor(
            DataSource dataSource,
            Duration cacheTtl,
            long maxCacheSize,
            boolean nonBlockingHotPath,
            OptzCacheFactory cacheFactory,
            MetadataDialect dialect) {
        this(dataSource, cacheTtl, maxCacheSize, nonBlockingHotPath, cacheFactory, dialect,
                DEFAULT_FAILURE_BACKOFF, DEFAULT_MAX_PINNED_TAGGED_ENTRIES);
    }

    JdbcMetadataExtractor(
            DataSource dataSource,
            Duration cacheTtl,
            long maxCacheSize,
            boolean nonBlockingHotPath,
            OptzCacheFactory cacheFactory,
            MetadataDialect dialect,
            Duration failureBackoff,
            int maxPinnedTaggedEntries) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        Objects.requireNonNull(cacheTtl, "cacheTtl");
        if (cacheTtl.isZero() || cacheTtl.isNegative()) {
            throw new IllegalArgumentException("cacheTtl must be positive");
        }
        if (maxCacheSize <= 0) {
            throw new IllegalArgumentException("maxCacheSize must be > 0");
        }
        Objects.requireNonNull(failureBackoff, "failureBackoff");
        if (failureBackoff.isNegative()) {
            throw new IllegalArgumentException("failureBackoff must not be negative");
        }
        if (maxPinnedTaggedEntries <= 0) {
            throw new IllegalArgumentException("maxPinnedTaggedEntries must be > 0");
        }
        Objects.requireNonNull(cacheFactory, "cacheFactory");
        this.nonBlockingHotPath = nonBlockingHotPath;
        this.refreshAfterNanos = cacheTtl.toNanos();
        this.failureBackoffNanos = failureBackoff.toNanos();
        this.maxPinnedTaggedEntries = maxPinnedTaggedEntries;
        // Hard expiry is 4x soft refresh in non-blocking mode so stale entries keep serving while refreshing.
        Duration hardExpiry = nonBlockingHotPath ? cacheTtl.multipliedBy(4) : cacheTtl;
        this.cache = cacheFactory.createSizeBounded(maxCacheSize, hardExpiry, true);
        this.inFlightKeys = nonBlockingHotPath ? ConcurrentHashMap.newKeySet() : null;
        if (nonBlockingHotPath) {
            ThreadPoolExecutor exec = new ThreadPoolExecutor(
                    1, 2, 30L, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(128),
                    r -> {
                        Thread t = new Thread(r, "dboptz-metadata");
                        t.setDaemon(true);
                        return t;
                    },
                    // AbortPolicy ensures RejectedExecutionException fires so triggerAsyncLoad cleans up inFlightKeys!
                    new ThreadPoolExecutor.AbortPolicy());
            exec.allowCoreThreadTimeOut(true);
            this.refreshExecutor = exec;
        } else {
            this.refreshExecutor = null;
        }
    }

    /** Returns the active {@link MetadataDialect}. */
    public MetadataDialect dialect() {
        return dialect;
    }

    /**
     * Returns the cached database sort/hash memory budget in bytes (for example PostgreSQL
     * {@code work_mem}), loaded opportunistically on the first metadata connection, or {@code -1L}
     * when unknown.
     *
     * @return memory budget in bytes, or {@code -1L}
     * @since 0.6.0
     */
    public long workMemBytes() {
        return cachedWorkMemBytes;
    }

    @Override
    public Optional<TableMetadata> findTable(String schema, String table) {
        if (table == null || table.isBlank()) {
            return Optional.empty();
        }
        String normSchema = (schema == null || schema.isBlank()) ? "" : schema.trim().toLowerCase(Locale.ROOT);
        String normTable = table.trim().toLowerCase(Locale.ROOT);
        String cacheKey = normSchema.isEmpty() ? normTable : normSchema + ":" + normTable;
        String effectiveSchema = normSchema.isEmpty() ? null : normSchema;

        // Check pinned security-tagged entries first so security tags never expire/evict to fail-open.
        CacheEntry entry = pinnedTaggedEntries.get(cacheKey);
        if (entry == null) {
            entry = cache.getIfPresent(cacheKey);
        }
        if (entry != null) {
            if (nonBlockingHotPath && (System.nanoTime() - entry.loadedAtNanos) >= refreshAfterNanos) {
                triggerAsyncLoad(cacheKey, effectiveSchema, normTable);
            }
            return entry.value;
        }

        if (nonBlockingHotPath) {
            triggerAsyncLoad(cacheKey, effectiveSchema, normTable);
            return Optional.empty();
        }

        // Synchronous path (rewriter/ITs): do NOT cache transient SQLException failures for the full TTL,
        // but still honor short failure backoff when configured to avoid hammering an unhealthy pool.
        if (isInFailureBackoff(cacheKey)) {
            return Optional.empty();
        }
        Optional<TableMetadata> loaded = loadTableOrNull(effectiveSchema, normTable);
        if (loaded == null) {
            recordFailureBackoff(cacheKey);
            return Optional.empty();
        }
        cacheLoaded(cacheKey, loaded);
        return loaded;
    }

    private void triggerAsyncLoad(String cacheKey, String schema, String table) {
        if (refreshExecutor == null || isInFailureBackoff(cacheKey) || !inFlightKeys.add(cacheKey)) {
            return;
        }
        try {
            refreshExecutor.execute(() -> {
                try {
                    Optional<TableMetadata> loaded = loadTableOrNull(schema, table);
                    if (loaded != null) {
                        cacheLoaded(cacheKey, loaded);
                    } else {
                        recordFailureBackoff(cacheKey);
                    }
                } finally {
                    inFlightKeys.remove(cacheKey);
                }
            });
        } catch (RejectedExecutionException ignored) {
            inFlightKeys.remove(cacheKey);
        }
    }

    private void cacheLoaded(String requestedKey, Optional<TableMetadata> loaded) {
        CacheEntry entry = new CacheEntry(loaded, System.nanoTime());
        failureBackoffUntilNanos.remove(requestedKey);
        cache.put(requestedKey, entry);
        boolean tagged = loaded.isPresent() && hasAnySemanticTag(loaded.get());
        if (tagged) {
            putPinnedIfAllowed(requestedKey, entry);
        } else {
            CacheEntry removed = pinnedTaggedEntries.remove(requestedKey);
            if (removed != null && removed.value().isPresent()) {
                TableMetadata prev = removed.value().get();
                String prevCanonical = prev.schema().toLowerCase(Locale.ROOT)
                        + ":" + prev.tableName().toLowerCase(Locale.ROOT);
                if (!prevCanonical.equals(requestedKey)) {
                    pinnedTaggedEntries.remove(prevCanonical, removed);
                }
            }
        }
        // Also populate canonical schema:table key when loaded via unqualified name to avoid duplicate loads.
        if (loaded.isPresent()) {
            TableMetadata tm = loaded.get();
            String canonical = tm.schema().toLowerCase(Locale.ROOT) + ":" + tm.tableName().toLowerCase(Locale.ROOT);
            if (!canonical.equals(requestedKey)) {
                failureBackoffUntilNanos.remove(canonical);
                cache.put(canonical, entry);
                if (tagged) {
                    putPinnedIfAllowed(canonical, entry);
                } else {
                    pinnedTaggedEntries.remove(canonical);
                }
            } else if (!tagged) {
                String unqual = tm.tableName().toLowerCase(Locale.ROOT);
                CacheEntry existingUnqual = pinnedTaggedEntries.get(unqual);
                if (existingUnqual != null
                        && existingUnqual.value().isPresent()
                        && existingUnqual.value().get().schema().equalsIgnoreCase(tm.schema())) {
                    pinnedTaggedEntries.remove(unqual, existingUnqual);
                }
            }
        }
    }

    private void putPinnedIfAllowed(String key, CacheEntry entry) {
        if (pinnedTaggedEntries.containsKey(key) || pinnedTaggedEntries.size() < maxPinnedTaggedEntries) {
            pinnedTaggedEntries.put(key, entry);
        }
    }

    private void recordFailureBackoff(String cacheKey) {
        if (failureBackoffNanos <= 0L) {
            return;
        }
        long now = System.nanoTime();
        long until = now + failureBackoffNanos;
        if (failureBackoffUntilNanos.size() >= MAX_FAILURE_BACKOFF_ENTRIES
                && !failureBackoffUntilNanos.containsKey(cacheKey)) {
            failureBackoffUntilNanos.entrySet().removeIf(e -> (e.getValue() - now) <= 0L);
            if (failureBackoffUntilNanos.size() >= MAX_FAILURE_BACKOFF_ENTRIES) {
                return;
            }
        }
        failureBackoffUntilNanos.put(cacheKey, until);
    }

    private boolean isInFailureBackoff(String cacheKey) {
        if (failureBackoffNanos <= 0L) {
            return false;
        }
        Long until = failureBackoffUntilNanos.get(cacheKey);
        if (until == null) {
            return false;
        }
        if ((until - System.nanoTime()) > 0L) {
            return true;
        }
        failureBackoffUntilNanos.remove(cacheKey, until);
        return false;
    }

    private static boolean hasAnySemanticTag(TableMetadata tm) {
        if (!tm.semanticTags().isEmpty()) {
            return true;
        }
        for (ColumnMetadata col : tm.columns().values()) {
            if (!col.semanticTags().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** Clears all cached and pinned table metadata entries. */
    public void invalidateAll() {
        pinnedTaggedEntries.clear();
        failureBackoffUntilNanos.clear();
        workMemLoaded.set(false);
        cachedWorkMemBytes = -1L;
        cache.invalidateAll();
    }

    /** Returns cache statistics snapshot for observability. */
    @Override
    public CacheStatsSnapshot cacheStats() {
        return cache.stats();
    }

    /**
     * Pre-loads metadata for all tables carrying {@code @dboptz:*} / {@code @sqloptz:*} table or
     * column comments via {@link MetadataDialect#bulkLoadTaggedTables(Connection, int)}.
     *
     * <p>All warmed tagged tables are pinned so W-TinyLFU eviction or {@code 4x cacheTtl} expiry
     * cannot re-open a fail-open window.
     *
     * @return number of tagged tables successfully pre-loaded
     * @since 0.4.0
     */
    public int warmUpTaggedTables() {
        try (Connection conn = dataSource.getConnection()) {
            maybeLoadWorkMem(conn);
            List<MetadataDialect.WarmedTable> warmed = dialect.bulkLoadTaggedTables(conn, WARMUP_MAX_TABLES);
            if (warmed == null || warmed.isEmpty()) {
                return 0;
            }
            Set<String> claimedUnqualified = new HashSet<>();
            long now = System.nanoTime();
            for (MetadataDialect.WarmedTable item : warmed) {
                TableMetadata tm = item.metadata();
                CacheEntry entry = new CacheEntry(Optional.of(tm), now);
                String canonical = tm.schema().toLowerCase(Locale.ROOT) + ":" + tm.tableName().toLowerCase(Locale.ROOT);
                cache.put(canonical, entry);
                putPinnedIfAllowed(canonical, entry);
                if (item.eligibleForUnqualifiedKey()
                        && claimedUnqualified.add(tm.tableName().toLowerCase(Locale.ROOT))) {
                    String unqual = tm.tableName().toLowerCase(Locale.ROOT);
                    cache.put(unqual, entry);
                    putPinnedIfAllowed(unqual, entry);
                }
            }
            LOG.info("bulk pre-loaded {} tagged table(s) into metadata cache via dialect '{}'",
                    warmed.size(), dialect.dialectId());
            return warmed.size();
        } catch (SQLException | RuntimeException e) {
            LOG.warn("failed to warm up tagged tables: {}", e.getClass().getSimpleName());
            return 0;
        }
    }

    @Override
    public void close() {
        if (refreshExecutor != null) {
            refreshExecutor.shutdownNow();
        }
    }

    /**
     * Loads table metadata, returning {@code null} on transient {@link SQLException} so callers
     * avoid negative-caching database blips for the full TTL.
     */
    private Optional<TableMetadata> loadTableOrNull(String schema, String table) {
        try (Connection conn = dataSource.getConnection()) {
            maybeLoadWorkMem(conn);
            return dialect.loadTable(conn, schema, table);
        } catch (SQLException | RuntimeException e) {
            LOG.warn("failed to extract metadata for table {}.{}: {}",
                    schema, table, e.getClass().getSimpleName());
            return null;
        }
    }

    private void maybeLoadWorkMem(Connection conn) {
        if (workMemLoaded.compareAndSet(false, true)) {
            boolean loaded = false;
            try {
                long bytes = dialect.queryWorkMemBytes(conn);
                if (bytes > 0L) {
                    cachedWorkMemBytes = bytes;
                    loaded = true;
                }
            } catch (RuntimeException ignored) {
                // Fail-open: disk-spill advisory degrades gracefully when work_mem is unavailable.
            } finally {
                if (!loaded) {
                    // Release latch on transient failure so subsequent loads can retry.
                    workMemLoaded.set(false);
                }
            }
        }
    }
}
