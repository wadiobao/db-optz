package io.github.wadiobao.sqloptz.jdbc.metadata;

import io.github.wadiobao.sqloptz.api.cache.CacheStatsSnapshot;
import io.github.wadiobao.sqloptz.api.cache.SqlOptzCache;
import io.github.wadiobao.sqloptz.api.cache.SqlOptzCacheFactory;
import io.github.wadiobao.sqloptz.api.metadata.ColumnMetadata;
import io.github.wadiobao.sqloptz.api.metadata.ForeignKeyMetadata;
import io.github.wadiobao.sqloptz.api.metadata.IndexMetadata;
import io.github.wadiobao.sqloptz.api.metadata.SchemaMetadata;
import io.github.wadiobao.sqloptz.api.metadata.SemanticTagParser;
import io.github.wadiobao.sqloptz.api.metadata.TableMetadata;
import io.github.wadiobao.sqloptz.api.metadata.TableStatsMetadata;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Extracts PostgreSQL table, column, index (including expression/functional indexes), foreign-key,
 * and statistics ({@code reltuples}, {@code pg_stat_get_live_tuples},
 * {@code pg_stat_get_mod_since_analyze}) metadata via JDBC catalog queries and caches results with
 * Caffeine.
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
public final class JdbcMetadataExtractor implements SchemaMetadata, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcMetadataExtractor.class);

    /** Default cache TTL for schema metadata. */
    public static final Duration DEFAULT_CACHE_TTL = Duration.ofMinutes(5);

    /** Default maximum number of cached table entries. */
    public static final long DEFAULT_MAX_CACHE_SIZE = 1_000L;

    private static final Pattern PG_TYPE_CAST = Pattern.compile("::[a-z0-9_ ]+");
    private static final Pattern DOUBLE_PAREN = Pattern.compile("\\(\\(([a-z0-9_]+)\\)\\)");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    /** Uses O(1) pg_stat_get_* and obj_description functions instead of heavy system views. */
    private static final String SQL_FIND_TABLE_IN_SCHEMA = """
            SELECT c.oid,
                   n.nspname,
                   c.relname,
                   CASE WHEN c.reltuples < 0 THEN -1 ELSE c.reltuples::bigint END AS est_rows,
                   COALESCE(pg_catalog.pg_stat_get_live_tuples(c.oid), -1) AS live_tuples,
                   COALESCE(pg_catalog.pg_stat_get_mod_since_analyze(c.oid), -1) AS mods_since_analyze,
                   pg_catalog.obj_description(c.oid, 'pg_class') AS table_comment
            FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            WHERE LOWER(n.nspname) = ? AND LOWER(c.relname) = ?
              AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
            ORDER BY (n.nspname = ?) DESC, (c.relname = ?) DESC
            LIMIT 1
            """;

    /** Resolves unqualified table names along current_schemas(false) in a single round-trip. */
    private static final String SQL_FIND_TABLE_IN_SEARCH_PATH = """
            SELECT c.oid,
                   n.nspname,
                   c.relname,
                   CASE WHEN c.reltuples < 0 THEN -1 ELSE c.reltuples::bigint END AS est_rows,
                   COALESCE(pg_catalog.pg_stat_get_live_tuples(c.oid), -1) AS live_tuples,
                   COALESCE(pg_catalog.pg_stat_get_mod_since_analyze(c.oid), -1) AS mods_since_analyze,
                   pg_catalog.obj_description(c.oid, 'pg_class') AS table_comment
            FROM unnest(pg_catalog.current_schemas(false)) WITH ORDINALITY AS sp(nspname, ord)
            JOIN pg_catalog.pg_namespace n ON n.nspname = sp.nspname
            JOIN pg_catalog.pg_class c ON c.relnamespace = n.oid
            WHERE LOWER(c.relname) = ?
              AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
            ORDER BY sp.ord, (c.relname = ?) DESC
            LIMIT 1
            """;

    private static final String SQL_COLUMNS = """
            SELECT a.attname,
                   pg_catalog.format_type(a.atttypid, a.atttypmod) AS data_type,
                   NOT a.attnotnull AS is_nullable,
                   pg_catalog.col_description(a.attrelid, a.attnum) AS col_comment
            FROM pg_catalog.pg_attribute a
            WHERE a.attrelid = ?
              AND a.attnum > 0
              AND NOT a.attisdropped
            ORDER BY a.attnum
            """;

    private static final int WARMUP_MAX_TABLES = 500;

    /**
     * Startup bulk discovery query returning OID, stats, table comment, and {@code search_path}
     * ordinal ({@code NULL} if outside {@code current_schemas(false)}) in 1 round-trip.
     * Fetches {@code WARMUP_MAX_TABLES + 1} rows to detect and log truncation loudly.
     */
    private static final String SQL_FIND_TAGGED_TABLES_BULK = """
            SELECT DISTINCT ON (c.oid)
                   c.oid,
                   n.nspname,
                   c.relname,
                   CASE WHEN c.reltuples < 0 THEN -1 ELSE c.reltuples::bigint END AS est_rows,
                   COALESCE(pg_catalog.pg_stat_get_live_tuples(c.oid), -1) AS live_tuples,
                   COALESCE(pg_catalog.pg_stat_get_mod_since_analyze(c.oid), -1) AS mods_since_analyze,
                   pg_catalog.obj_description(c.oid, 'pg_class') AS table_comment,
                   sp.ord AS search_path_ord
            FROM pg_catalog.pg_description d
            JOIN pg_catalog.pg_class c ON c.oid = d.objoid
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            LEFT JOIN unnest(pg_catalog.current_schemas(false)) WITH ORDINALITY AS sp(nspname, ord)
                   ON sp.nspname = n.nspname
            WHERE d.classoid = 'pg_catalog.pg_class'::regclass
              AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
              AND n.nspname NOT IN ('pg_catalog', 'information_schema')
              AND LOWER(d.description) LIKE '%@sqloptz:%'
            ORDER BY c.oid
            LIMIT 501
            """;

    private static final String SQL_COLUMNS_BULK = """
            SELECT a.attrelid,
                   a.attname,
                   pg_catalog.format_type(a.atttypid, a.atttypmod) AS data_type,
                   NOT a.attnotnull AS is_nullable,
                   pg_catalog.col_description(a.attrelid, a.attnum) AS col_comment
            FROM pg_catalog.pg_attribute a
            WHERE a.attrelid = ANY(?)
              AND a.attnum > 0
              AND NOT a.attisdropped
            ORDER BY a.attrelid, a.attnum
            """;

    private static final String SQL_INDEXES_BULK = """
            SELECT i.indrelid,
                   ic.relname AS index_name,
                   am.amname AS access_method,
                   i.indisunique,
                   i.indisprimary,
                   k.pos,
                   k.attnum,
                   CASE WHEN k.attnum > 0 THEN a.attname
                        ELSE pg_catalog.pg_get_indexdef(i.indexrelid, k.pos::int, true)
                   END AS key_def
            FROM pg_catalog.pg_index i
            JOIN pg_catalog.pg_class ic ON ic.oid = i.indexrelid
            JOIN pg_catalog.pg_am am ON am.oid = ic.relam
            CROSS JOIN LATERAL unnest(i.indkey::smallint[]) WITH ORDINALITY AS k(attnum, pos)
            LEFT JOIN pg_catalog.pg_attribute a
                   ON a.attrelid = i.indrelid AND a.attnum = k.attnum AND k.attnum > 0
            WHERE i.indrelid = ANY(?)
              AND i.indisvalid
              AND k.pos <= i.indnkeyatts
            ORDER BY i.indrelid, ic.relname, k.pos
            """;

    private static final String SQL_FOREIGN_KEYS_BULK = """
            SELECT con.conrelid,
                   con.confrelid,
                   con.conname,
                   cn.nspname AS child_schema,
                   cc.relname AS child_table,
                   ARRAY(
                       SELECT a.attname
                       FROM unnest(con.conkey) WITH ORDINALITY AS k(attnum, pos)
                       JOIN pg_catalog.pg_attribute a
                         ON a.attrelid = con.conrelid AND a.attnum = k.attnum
                       ORDER BY k.pos
                   ) AS child_cols,
                   pn.nspname AS parent_schema,
                   pc.relname AS parent_table,
                   ARRAY(
                       SELECT a.attname
                       FROM unnest(con.confkey) WITH ORDINALITY AS k(attnum, pos)
                       JOIN pg_catalog.pg_attribute a
                         ON a.attrelid = con.confrelid AND a.attnum = k.attnum
                       ORDER BY k.pos
                   ) AS parent_cols,
                   EXISTS (
                       SELECT 1
                       FROM pg_catalog.pg_index idx
                       JOIN pg_catalog.pg_class ic ON ic.oid = idx.indexrelid
                       JOIN pg_catalog.pg_am am ON am.oid = ic.relam
                       WHERE idx.indrelid = con.conrelid
                         AND idx.indisvalid
                         AND am.amname = 'btree'
                         AND idx.indnkeyatts >= array_length(con.conkey, 1)
                         AND (
                             SELECT array_agg(ik.attnum ORDER BY ik.pos)
                             FROM unnest(idx.indkey::smallint[]) WITH ORDINALITY AS ik(attnum, pos)
                             WHERE ik.pos <= array_length(con.conkey, 1)
                         ) = con.conkey
                   ) AS indexed_on_child
            FROM pg_catalog.pg_constraint con
            JOIN pg_catalog.pg_class cc ON cc.oid = con.conrelid
            JOIN pg_catalog.pg_namespace cn ON cn.oid = cc.relnamespace
            JOIN pg_catalog.pg_class pc ON pc.oid = con.confrelid
            JOIN pg_catalog.pg_namespace pn ON pn.oid = pc.relnamespace
            WHERE con.contype = 'f'
              AND (con.conrelid = ANY(?) OR con.confrelid = ANY(?))
            """;

    /** Uses pg_attribute for plain column keys and invokes pg_get_indexdef only for expressions. */
    private static final String SQL_INDEXES = """
            SELECT ic.relname AS index_name,
                   am.amname AS access_method,
                   i.indisunique,
                   i.indisprimary,
                   k.pos,
                   k.attnum,
                   CASE WHEN k.attnum > 0 THEN a.attname
                        ELSE pg_catalog.pg_get_indexdef(i.indexrelid, k.pos::int, true)
                   END AS key_def
            FROM pg_catalog.pg_index i
            JOIN pg_catalog.pg_class ic ON ic.oid = i.indexrelid
            JOIN pg_catalog.pg_am am ON am.oid = ic.relam
            CROSS JOIN LATERAL unnest(i.indkey::smallint[]) WITH ORDINALITY AS k(attnum, pos)
            LEFT JOIN pg_catalog.pg_attribute a
                   ON a.attrelid = i.indrelid AND a.attnum = k.attnum AND k.attnum > 0
            WHERE i.indrelid = ?
              AND i.indisvalid
              AND k.pos <= i.indnkeyatts
            ORDER BY ic.relname, k.pos
            """;

    private static final String SQL_FOREIGN_KEYS = """
            SELECT con.conname,
                   cn.nspname AS child_schema,
                   cc.relname AS child_table,
                   ARRAY(
                       SELECT a.attname
                       FROM unnest(con.conkey) WITH ORDINALITY AS k(attnum, pos)
                       JOIN pg_catalog.pg_attribute a
                         ON a.attrelid = con.conrelid AND a.attnum = k.attnum
                       ORDER BY k.pos
                   ) AS child_cols,
                   pn.nspname AS parent_schema,
                   pc.relname AS parent_table,
                   ARRAY(
                       SELECT a.attname
                       FROM unnest(con.confkey) WITH ORDINALITY AS k(attnum, pos)
                       JOIN pg_catalog.pg_attribute a
                         ON a.attrelid = con.confrelid AND a.attnum = k.attnum
                       ORDER BY k.pos
                   ) AS parent_cols,
                   EXISTS (
                       SELECT 1
                       FROM pg_catalog.pg_index idx
                       JOIN pg_catalog.pg_class ic ON ic.oid = idx.indexrelid
                       JOIN pg_catalog.pg_am am ON am.oid = ic.relam
                       WHERE idx.indrelid = con.conrelid
                         AND idx.indisvalid
                         AND am.amname = 'btree'
                         AND idx.indnkeyatts >= array_length(con.conkey, 1)
                         AND (
                             SELECT array_agg(ik.attnum ORDER BY ik.pos)
                             FROM unnest(idx.indkey::smallint[]) WITH ORDINALITY AS ik(attnum, pos)
                             WHERE ik.pos <= array_length(con.conkey, 1)
                         ) = con.conkey
                   ) AS indexed_on_child,
                   (con.conrelid = ?) AS is_outgoing,
                   (con.confrelid = ?) AS is_incoming
            FROM pg_catalog.pg_constraint con
            JOIN pg_catalog.pg_class cc ON cc.oid = con.conrelid
            JOIN pg_catalog.pg_namespace cn ON cn.oid = cc.relnamespace
            JOIN pg_catalog.pg_class pc ON pc.oid = con.confrelid
            JOIN pg_catalog.pg_namespace pn ON pn.oid = pc.relnamespace
            WHERE con.contype = 'f'
              AND (con.conrelid = ? OR con.confrelid = ?)
            """;

    private static final int MAX_PINNED_TAGGED_ENTRIES = 2_000;

    private final DataSource dataSource;
    private final SqlOptzCache<String, CacheEntry> cache;
    /**
     * Pinned store for {@code @sqloptz:*}-tagged tables so W-TinyLFU eviction or {@code 4x cacheTtl}
     * hard expiry never re-opens a fail-open window for tag-driven security guards.
     */
    private final ConcurrentHashMap<String, CacheEntry> pinnedTaggedEntries = new ConcurrentHashMap<>();
    private final long refreshAfterNanos;
    private final boolean nonBlockingHotPath;
    private final Set<String> inFlightKeys;
    private final ExecutorService refreshExecutor;

    private record CacheEntry(Optional<TableMetadata> value, long loadedAtNanos) {
    }

    /**
     * Creates a synchronous extractor using {@link #DEFAULT_CACHE_TTL} and
     * {@link #DEFAULT_MAX_CACHE_SIZE} (suitable for offline tools, {@code SafeSqlRewriter}, and
     * deterministic integration tests).
     *
     * @param dataSource underlying PostgreSQL data source (not wrapped by proxy); never {@code null}
     */
    public JdbcMetadataExtractor(DataSource dataSource) {
        this(dataSource, DEFAULT_CACHE_TTL, DEFAULT_MAX_CACHE_SIZE, false, SqlOptzCacheFactory.defaultFactory());
    }

    /**
     * Creates a synchronous extractor with custom cache settings.
     *
     * @param dataSource   underlying PostgreSQL data source; never {@code null}
     * @param cacheTtl     duration before cached table metadata expires; must be positive
     * @param maxCacheSize maximum number of tables to cache; must be {@code > 0}
     */
    public JdbcMetadataExtractor(DataSource dataSource, Duration cacheTtl, long maxCacheSize) {
        this(dataSource, cacheTtl, maxCacheSize, false, SqlOptzCacheFactory.defaultFactory());
    }

    /**
     * Creates a non-blocking extractor safe for JDBC proxy hot paths.
     */
    public static JdbcMetadataExtractor nonBlocking(DataSource dataSource, Duration cacheTtl, long maxCacheSize) {
        return new JdbcMetadataExtractor(
                dataSource, cacheTtl, maxCacheSize, true, SqlOptzCacheFactory.defaultFactory());
    }

    /**
     * Creates a non-blocking extractor using a custom {@link SqlOptzCacheFactory}.
     *
     * @since 0.4.0
     */
    public static JdbcMetadataExtractor nonBlocking(
            DataSource dataSource,
            Duration cacheTtl,
            long maxCacheSize,
            SqlOptzCacheFactory cacheFactory) {
        return new JdbcMetadataExtractor(
                dataSource, cacheTtl, maxCacheSize, true,
                cacheFactory == null ? SqlOptzCacheFactory.defaultFactory() : cacheFactory);
    }

    private JdbcMetadataExtractor(
            DataSource dataSource,
            Duration cacheTtl,
            long maxCacheSize,
            boolean nonBlockingHotPath,
            SqlOptzCacheFactory cacheFactory) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        Objects.requireNonNull(cacheTtl, "cacheTtl");
        if (cacheTtl.isZero() || cacheTtl.isNegative()) {
            throw new IllegalArgumentException("cacheTtl must be positive");
        }
        if (maxCacheSize <= 0) {
            throw new IllegalArgumentException("maxCacheSize must be > 0");
        }
        Objects.requireNonNull(cacheFactory, "cacheFactory");
        this.nonBlockingHotPath = nonBlockingHotPath;
        this.refreshAfterNanos = cacheTtl.toNanos();
        // Hard expiry is 4x soft refresh in non-blocking mode so stale entries keep serving while refreshing.
        Duration hardExpiry = nonBlockingHotPath ? cacheTtl.multipliedBy(4) : cacheTtl;
        this.cache = cacheFactory.createSizeBounded(maxCacheSize, hardExpiry, true);
        this.inFlightKeys = nonBlockingHotPath ? ConcurrentHashMap.newKeySet() : null;
        if (nonBlockingHotPath) {
            ThreadPoolExecutor exec = new ThreadPoolExecutor(
                    1, 2, 30L, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(128),
                    r -> {
                        Thread t = new Thread(r, "sqloptz-metadata");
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

    @Override
    public Optional<TableMetadata> findTable(String schema, String table) {
        if (table == null || table.isBlank()) {
            return Optional.empty();
        }
        String normSchema = (schema == null || schema.isBlank()) ? "" : schema.trim().toLowerCase(Locale.ROOT);
        String normTable = table.trim().toLowerCase(Locale.ROOT);
        String cacheKey = normSchema.isEmpty() ? normTable : normSchema + ":" + normTable;
        String effectiveSchema = normSchema.isEmpty() ? null : normSchema;

        // Check pinned @sqloptz:*-tagged entries first so security tags never expire/evict to fail-open.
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

        // Synchronous path (rewriter/ITs): do NOT cache transient SQLException failures.
        Optional<TableMetadata> loaded = loadTableOrNull(effectiveSchema, normTable);
        if (loaded == null) {
            return Optional.empty();
        }
        cacheLoaded(cacheKey, loaded);
        return loaded;
    }

    private void triggerAsyncLoad(String cacheKey, String schema, String table) {
        if (refreshExecutor == null || !inFlightKeys.add(cacheKey)) {
            return;
        }
        try {
            refreshExecutor.execute(() -> {
                try {
                    Optional<TableMetadata> loaded = loadTableOrNull(schema, table);
                    if (loaded != null) {
                        cacheLoaded(cacheKey, loaded);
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
        cache.put(requestedKey, entry);
        boolean tagged = loaded.isPresent() && hasAnySemanticTag(loaded.get());
        if (tagged && pinnedTaggedEntries.size() < MAX_PINNED_TAGGED_ENTRIES) {
            pinnedTaggedEntries.put(requestedKey, entry);
        }
        // Also populate canonical schema:table key when loaded via unqualified name to avoid duplicate loads.
        if (loaded.isPresent()) {
            TableMetadata tm = loaded.get();
            String canonical = tm.schema().toLowerCase(Locale.ROOT) + ":" + tm.tableName().toLowerCase(Locale.ROOT);
            if (!canonical.equals(requestedKey)) {
                cache.put(canonical, entry);
                if (tagged && pinnedTaggedEntries.size() < MAX_PINNED_TAGGED_ENTRIES) {
                    pinnedTaggedEntries.put(canonical, entry);
                }
            }
        }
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
        cache.invalidateAll();
    }

    /** Returns cache statistics snapshot for observability. */
    public CacheStatsSnapshot cacheStats() {
        return cache.stats();
    }

    /**
     * Pre-loads metadata for all tables carrying {@code @sqloptz:*} table or column comments in
     * {@code pg_catalog.pg_description} using **1 pooled connection and 4 bulk catalog queries**
     * (O(1) round-trips instead of O(4N)).
     *
     * <p>Respects PostgreSQL {@code current_schemas(false)} ({@code search_path}) priority:
     * unqualified cache keys ({@code table}) are ONLY populated for tables in {@code search_path}
     * (with lowest ordinal winning), preventing cross-schema cache poisoning from non-search_path
     * schemas. All warmed tagged tables are pinned so W-TinyLFU eviction or {@code 4x cacheTtl}
     * expiry cannot re-open a fail-open window.
     *
     * @return number of tagged tables successfully pre-loaded
     * @since 0.4.0
     */
    public int warmUpTaggedTables() {
        try (Connection conn = dataSource.getConnection()) {
            List<BulkTableHeader> headers = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(SQL_FIND_TAGGED_TABLES_BULK);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    TableStatsMetadata stats = new TableStatsMetadata(rs.getLong(4), rs.getLong(5), rs.getLong(6));
                    Map<String, String> tags = SemanticTagParser.parse(rs.getString(7));
                    Object ordObj = rs.getObject(8);
                    int searchPathOrd = ordObj instanceof Number n ? n.intValue() : Integer.MAX_VALUE;
                    headers.add(new BulkTableHeader(
                            rs.getLong(1), rs.getString(2), rs.getString(3), stats, tags, searchPathOrd));
                }
            }
            if (headers.isEmpty()) {
                return 0;
            }
            if (headers.size() > WARMUP_MAX_TABLES) {
                LOG.error("more than {} @sqloptz-tagged tables exist in PostgreSQL; truncating warmup at {} — "
                        + "some tag-driven tables will require lazy loading", WARMUP_MAX_TABLES, WARMUP_MAX_TABLES);
                headers = new ArrayList<>(headers.subList(0, WARMUP_MAX_TABLES));
            }

            Long[] oidArray = new Long[headers.size()];
            for (int i = 0; i < headers.size(); i++) {
                oidArray[i] = headers.get(i).oid;
            }
            Array sqlOids = conn.createArrayOf("bigint", oidArray);
            try {
                Map<Long, Map<String, ColumnMetadata>> colsByOid = loadColumnsBulk(conn, sqlOids);
                Map<Long, List<IndexMetadata>> idxsByOid = loadIndexesBulk(conn, sqlOids);
                Map<Long, List<ForeignKeyMetadata>> outgoingByOid = new java.util.HashMap<>();
                Map<Long, List<ForeignKeyMetadata>> incomingByOid = new java.util.HashMap<>();
                loadForeignKeysBulk(conn, sqlOids, outgoingByOid, incomingByOid);

                // Sort by search_path ordinal ascending so the first matching schema in current_schemas(false)
                // deterministically wins any unqualified cache key (zero cross-schema poisoning).
                headers.sort((a, b) -> {
                    int c = Integer.compare(a.searchPathOrd, b.searchPathOrd);
                    if (c != 0) {
                        return c;
                    }
                    c = a.schema.compareTo(b.schema);
                    return c != 0 ? c : a.tableName.compareTo(b.tableName);
                });

                Set<String> claimedUnqualified = new HashSet<>();
                long now = System.nanoTime();
                for (BulkTableHeader h : headers) {
                    Map<String, ColumnMetadata> cols = colsByOid.getOrDefault(h.oid, Map.of());
                    List<String> colOrder = new ArrayList<>(cols.keySet());
                    List<IndexMetadata> idxs = idxsByOid.getOrDefault(h.oid, List.of());
                    List<ForeignKeyMetadata> outFks = outgoingByOid.getOrDefault(h.oid, List.of());
                    List<ForeignKeyMetadata> inFks = incomingByOid.getOrDefault(h.oid, List.of());
                    TableMetadata tm = new TableMetadata(
                            h.schema.toLowerCase(Locale.ROOT),
                            h.tableName.toLowerCase(Locale.ROOT),
                            cols, colOrder, idxs, h.stats, outFks, inFks, h.semanticTags);
                    CacheEntry entry = new CacheEntry(Optional.of(tm), now);
                    String canonical = tm.schema() + ":" + tm.tableName();
                    cache.put(canonical, entry);
                    if (pinnedTaggedEntries.size() < MAX_PINNED_TAGGED_ENTRIES) {
                        pinnedTaggedEntries.put(canonical, entry);
                    }
                    // ONLY populate unqualified key when table lives in current_schemas(false) and is the winner.
                    if (h.searchPathOrd < Integer.MAX_VALUE && claimedUnqualified.add(tm.tableName())) {
                        cache.put(tm.tableName(), entry);
                        if (pinnedTaggedEntries.size() < MAX_PINNED_TAGGED_ENTRIES) {
                            pinnedTaggedEntries.put(tm.tableName(), entry);
                        }
                    }
                }
                LOG.info("bulk pre-loaded {} @sqloptz-tagged table(s) into metadata cache (4 catalog queries)",
                        headers.size());
                return headers.size();
            } finally {
                try {
                    sqlOids.free();
                } catch (SQLException | RuntimeException ignored) {
                }
            }
        } catch (SQLException | RuntimeException e) {
            LOG.warn("failed to warm up @sqloptz-tagged tables: {}", e.getClass().getSimpleName());
            return 0;
        }
    }

    private record BulkTableHeader(
            long oid,
            String schema,
            String tableName,
            TableStatsMetadata stats,
            Map<String, String> semanticTags,
            int searchPathOrd) {
    }

    private static Map<Long, Map<String, ColumnMetadata>> loadColumnsBulk(Connection conn, Array oids)
            throws SQLException {
        Map<Long, Map<String, ColumnMetadata>> result = new java.util.HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(SQL_COLUMNS_BULK)) {
            ps.setArray(1, oids);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long oid = rs.getLong(1);
                    String name = rs.getString(2).toLowerCase(Locale.ROOT);
                    String type = rs.getString(3);
                    boolean nullable = rs.getBoolean(4);
                    Map<String, String> tags = SemanticTagParser.parse(rs.getString(5));
                    result.computeIfAbsent(oid, k -> new LinkedHashMap<>())
                            .put(name, new ColumnMetadata(name, type, nullable, tags));
                }
            }
        }
        return result;
    }

    private static Map<Long, List<IndexMetadata>> loadIndexesBulk(Connection conn, Array oids)
            throws SQLException {
        Map<Long, Map<String, IndexBuilder>> buildersByOid = new java.util.HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(SQL_INDEXES_BULK)) {
            ps.setArray(1, oids);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long oid = rs.getLong(1);
                    String idxName = rs.getString(2);
                    String am = rs.getString(3);
                    boolean unique = rs.getBoolean(4);
                    boolean primary = rs.getBoolean(5);
                    short attnum = rs.getShort(7);
                    String keyDef = rs.getString(8);
                    Map<String, IndexBuilder> byName = buildersByOid.computeIfAbsent(oid, k -> new LinkedHashMap<>());
                    IndexBuilder builder = byName.computeIfAbsent(
                            idxName, n -> new IndexBuilder(n, am, unique, primary));
                    if (attnum > 0 && keyDef != null) {
                        builder.columns.add(stripQuotes(keyDef).toLowerCase(Locale.ROOT));
                    } else if (attnum == 0 && keyDef != null) {
                        builder.expressions.add(normalizeExpression(keyDef));
                    }
                }
            }
        }
        Map<Long, List<IndexMetadata>> result = new java.util.HashMap<>(buildersByOid.size() * 2);
        for (Map.Entry<Long, Map<String, IndexBuilder>> entry : buildersByOid.entrySet()) {
            List<IndexMetadata> list = new ArrayList<>(entry.getValue().size());
            for (IndexBuilder b : entry.getValue().values()) {
                list.add(new IndexMetadata(b.name, b.accessMethod, b.columns, b.expressions, b.unique, b.primary));
            }
            result.put(entry.getKey(), list);
        }
        return result;
    }

    private static void loadForeignKeysBulk(
            Connection conn,
            Array oids,
            Map<Long, List<ForeignKeyMetadata>> outgoingByOid,
            Map<Long, List<ForeignKeyMetadata>> incomingByOid) {
        try (PreparedStatement ps = conn.prepareStatement(SQL_FOREIGN_KEYS_BULK)) {
            ps.setArray(1, oids);
            ps.setArray(2, oids);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long childOid = rs.getLong(1);
                    long parentOid = rs.getLong(2);
                    ForeignKeyMetadata fk = new ForeignKeyMetadata(
                            rs.getString(3),
                            rs.getString(4).toLowerCase(Locale.ROOT),
                            rs.getString(5).toLowerCase(Locale.ROOT),
                            readLowerStringArray(rs.getArray(6)),
                            rs.getString(7).toLowerCase(Locale.ROOT),
                            rs.getString(8).toLowerCase(Locale.ROOT),
                            readLowerStringArray(rs.getArray(9)),
                            rs.getBoolean(10));
                    outgoingByOid.computeIfAbsent(childOid, k -> new ArrayList<>()).add(fk);
                    incomingByOid.computeIfAbsent(parentOid, k -> new ArrayList<>()).add(fk);
                }
            }
        } catch (SQLException | RuntimeException e) {
            LOG.debug("could not bulk-load foreign keys during warmup: {}", e.getClass().getSimpleName());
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
            TableOid target = resolveTableOid(conn, schema, table);
            if (target == null) {
                return Optional.empty();
            }
            Map<String, ColumnMetadata> columns = loadColumns(conn, target.oid);
            List<String> columnOrder = new ArrayList<>(columns.keySet());
            List<IndexMetadata> indexes = loadIndexes(conn, target.oid);
            ForeignKeyPair fks = loadForeignKeys(conn, target.oid);
            return Optional.of(new TableMetadata(
                    target.schema,
                    target.tableName,
                    columns,
                    columnOrder,
                    indexes,
                    target.stats,
                    fks.outgoing,
                    fks.incoming,
                    target.semanticTags));
        } catch (SQLException | RuntimeException e) {
            LOG.warn("failed to extract metadata for table {}.{}: {}",
                    schema, table, e.getClass().getSimpleName());
            return null;
        }
    }

    private record TableOid(
            long oid,
            String schema,
            String tableName,
            TableStatsMetadata stats,
            Map<String, String> semanticTags) {
    }

    private record ForeignKeyPair(List<ForeignKeyMetadata> outgoing, List<ForeignKeyMetadata> incoming) {
    }

    private TableOid resolveTableOid(Connection conn, String explicitSchema, String table) throws SQLException {
        if (explicitSchema != null) {
            try (PreparedStatement ps = conn.prepareStatement(SQL_FIND_TABLE_IN_SCHEMA)) {
                ps.setString(1, explicitSchema);
                ps.setString(2, table);
                ps.setString(3, explicitSchema);
                ps.setString(4, table);
                return readTableOid(ps);
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(SQL_FIND_TABLE_IN_SEARCH_PATH)) {
            ps.setString(1, table);
            ps.setString(2, table);
            return readTableOid(ps);
        }
    }

    private static TableOid readTableOid(PreparedStatement ps) throws SQLException {
        try (ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                TableStatsMetadata stats = new TableStatsMetadata(
                        rs.getLong(4),
                        rs.getLong(5),
                        rs.getLong(6));
                Map<String, String> tags = SemanticTagParser.parse(rs.getString(7));
                return new TableOid(rs.getLong(1), rs.getString(2), rs.getString(3), stats, tags);
            }
        }
        return null;
    }

    private Map<String, ColumnMetadata> loadColumns(Connection conn, long tableOid) throws SQLException {
        Map<String, ColumnMetadata> columns = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(SQL_COLUMNS)) {
            ps.setLong(1, tableOid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1).toLowerCase(Locale.ROOT);
                    String type = rs.getString(2);
                    boolean nullable = rs.getBoolean(3);
                    Map<String, String> tags = SemanticTagParser.parse(rs.getString(4));
                    columns.put(name, new ColumnMetadata(name, type, nullable, tags));
                }
            }
        }
        return columns;
    }

    private List<IndexMetadata> loadIndexes(Connection conn, long tableOid) throws SQLException {
        Map<String, IndexBuilder> builders = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(SQL_INDEXES)) {
            ps.setLong(1, tableOid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String idxName = rs.getString(1);
                    String am = rs.getString(2);
                    boolean unique = rs.getBoolean(3);
                    boolean primary = rs.getBoolean(4);
                    short attnum = rs.getShort(6);
                    String keyDef = rs.getString(7);

                    IndexBuilder builder = builders.computeIfAbsent(
                            idxName, n -> new IndexBuilder(n, am, unique, primary));
                    if (attnum > 0 && keyDef != null) {
                        builder.columns.add(stripQuotes(keyDef).toLowerCase(Locale.ROOT));
                    } else if (attnum == 0 && keyDef != null) {
                        builder.expressions.add(normalizeExpression(keyDef));
                    }
                }
            }
        }
        List<IndexMetadata> result = new ArrayList<>(builders.size());
        for (IndexBuilder b : builders.values()) {
            result.add(new IndexMetadata(b.name, b.accessMethod, b.columns, b.expressions, b.unique, b.primary));
        }
        return result;
    }

    private ForeignKeyPair loadForeignKeys(Connection conn, long tableOid) {
        List<ForeignKeyMetadata> outgoing = new ArrayList<>();
        List<ForeignKeyMetadata> incoming = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SQL_FOREIGN_KEYS)) {
            ps.setLong(1, tableOid);
            ps.setLong(2, tableOid);
            ps.setLong(3, tableOid);
            ps.setLong(4, tableOid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String conName = rs.getString(1);
                    String childSchema = rs.getString(2).toLowerCase(Locale.ROOT);
                    String childTable = rs.getString(3).toLowerCase(Locale.ROOT);
                    List<String> childCols = readLowerStringArray(rs.getArray(4));
                    String parentSchema = rs.getString(5).toLowerCase(Locale.ROOT);
                    String parentTable = rs.getString(6).toLowerCase(Locale.ROOT);
                    List<String> parentCols = readLowerStringArray(rs.getArray(7));
                    boolean indexedOnChild = rs.getBoolean(8);
                    boolean isOutgoing = rs.getBoolean(9);
                    boolean isIncoming = rs.getBoolean(10);

                    ForeignKeyMetadata fk = new ForeignKeyMetadata(
                            conName, childSchema, childTable, childCols,
                            parentSchema, parentTable, parentCols, indexedOnChild);
                    if (isOutgoing) {
                        outgoing.add(fk);
                    }
                    if (isIncoming) {
                        incoming.add(fk);
                    }
                }
            }
        } catch (SQLException | RuntimeException e) {
            LOG.debug("could not load foreign keys for oid={}: {}", tableOid, e.getClass().getSimpleName());
        }
        return new ForeignKeyPair(outgoing, incoming);
    }

    private static List<String> readLowerStringArray(Array arr) throws SQLException {
        if (arr == null) {
            return List.of();
        }
        Object raw = arr.getArray();
        if (raw instanceof String[] names) {
            List<String> lower = new ArrayList<>(names.length);
            for (String n : names) {
                if (n != null) {
                    lower.add(n.toLowerCase(Locale.ROOT));
                }
            }
            return lower;
        }
        return List.of();
    }

    /**
     * Normalises a PostgreSQL index expression definition (for example {@code lower((email)::text)})
     * into a canonical signature ({@code lower(email)}) matching {@code FunctionOnColumnRef}.
     */
    static String normalizeExpression(String raw) {
        String s = raw.trim().toLowerCase(Locale.ROOT);
        s = PG_TYPE_CAST.matcher(s).replaceAll("");
        while (s.startsWith("(") && s.endsWith(")") && isWrappedByOuterParens(s)) {
            s = s.substring(1, s.length() - 1).trim();
        }
        s = DOUBLE_PAREN.matcher(s).replaceAll("($1)");
        s = WHITESPACE.matcher(s).replaceAll(" ");
        return s;
    }

    private static boolean isWrappedByOuterParens(String s) {
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0 && i < s.length() - 1) {
                    return false;
                }
            }
        }
        return depth == 0;
    }

    private static String stripQuotes(String s) {
        String trimmed = s.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static final class IndexBuilder {
        final String name;
        final String accessMethod;
        final boolean unique;
        final boolean primary;
        final List<String> columns = new ArrayList<>();
        final Set<String> expressions = new HashSet<>();

        IndexBuilder(String name, String accessMethod, boolean unique, boolean primary) {
            this.name = name;
            this.accessMethod = accessMethod;
            this.unique = unique;
            this.primary = primary;
        }
    }
}
