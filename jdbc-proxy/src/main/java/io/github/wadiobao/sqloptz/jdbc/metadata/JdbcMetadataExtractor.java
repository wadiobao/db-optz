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
            WHERE n.nspname = ? AND c.relname = ?
              AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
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
            WHERE c.relname = ?
              AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
            ORDER BY sp.ord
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

    /**
     * Startup warm-up query finding all tables carrying {@code @sqloptz:*} table or column comments
     * so tag-driven security guards never face a cold-start fail-open window.
     */
    private static final String SQL_FIND_TAGGED_TABLES = """
            SELECT DISTINCT n.nspname, c.relname
            FROM pg_catalog.pg_description d
            JOIN pg_catalog.pg_class c ON c.oid = d.objoid
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            WHERE d.classoid = 'pg_catalog.pg_class'::regclass
              AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
              AND n.nspname NOT IN ('pg_catalog', 'information_schema')
              AND LOWER(d.description) LIKE '%@sqloptz:%'
            LIMIT 500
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

    private final DataSource dataSource;
    private final SqlOptzCache<String, CacheEntry> cache;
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
        this(dataSource, DEFAULT_CACHE_TTL, DEFAULT_MAX_CACHE_SIZE, false);
    }

    /**
     * Creates a synchronous extractor with custom cache settings.
     *
     * @param dataSource   underlying PostgreSQL data source; never {@code null}
     * @param cacheTtl     duration before cached table metadata expires; never {@code null}
     * @param maxCacheSize maximum number of tables to cache; must be {@code > 0}
     */
    public JdbcMetadataExtractor(DataSource dataSource, Duration cacheTtl, long maxCacheSize) {
        this(dataSource, cacheTtl, maxCacheSize, false);
    }

    /**
     * Creates a non-blocking extractor safe for JDBC proxy hot paths.
     *
     * <p>Cache misses and stale entries trigger asynchronous background loads on a dedicated daemon
     * thread and never call {@code dataSource.getConnection()} on the caller's request thread,
     * preventing HikariCP nested connection-pool starvation deadlocks.
     *
     * @param dataSource   underlying unwrapped PostgreSQL data source; never {@code null}
     * @param cacheTtl     soft refresh interval for cached entries; never {@code null}
     * @param maxCacheSize maximum number of cached tables; must be {@code > 0}
     * @return non-blocking extractor instance
     * @since 0.3.0
     */
    public static JdbcMetadataExtractor nonBlocking(DataSource dataSource, Duration cacheTtl, long maxCacheSize) {
        return new JdbcMetadataExtractor(dataSource, cacheTtl, maxCacheSize, true);
    }

    private JdbcMetadataExtractor(
            DataSource dataSource,
            Duration cacheTtl,
            long maxCacheSize,
            boolean nonBlockingHotPath) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        Objects.requireNonNull(cacheTtl, "cacheTtl");
        if (maxCacheSize <= 0) {
            throw new IllegalArgumentException("maxCacheSize must be > 0");
        }
        this.nonBlockingHotPath = nonBlockingHotPath;
        this.refreshAfterNanos = cacheTtl.toNanos();
        // Hard expiry is 4x soft refresh in non-blocking mode so stale entries keep serving while refreshing.
        Duration hardExpiry = nonBlockingHotPath ? cacheTtl.multipliedBy(4) : cacheTtl;
        this.cache = SqlOptzCacheFactory.defaultFactory().createSizeBounded(maxCacheSize, hardExpiry, true);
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
                    new ThreadPoolExecutor.DiscardPolicy());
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

        CacheEntry entry = cache.getIfPresent(cacheKey);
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
        // Also populate canonical schema:table key when loaded via unqualified name to avoid duplicate loads.
        if (loaded.isPresent()) {
            TableMetadata tm = loaded.get();
            String canonical = tm.schema() + ":" + tm.tableName();
            if (!canonical.equals(requestedKey)) {
                cache.put(canonical, entry);
            }
        }
    }

    /** Clears all cached table metadata entries. */
    public void invalidateAll() {
        cache.invalidateAll();
    }

    /** Returns cache statistics snapshot for observability. */
    public CacheStatsSnapshot cacheStats() {
        return cache.stats();
    }

    /**
     * Pre-loads metadata for all tables carrying {@code @sqloptz:*} table or column comments in
     * {@code pg_catalog.pg_description}.
     *
     * <p>Invoke once during application startup (before serving traffic) when tag-driven security
     * guards (such as {@code @sqloptz:tenant-scoped}, {@code @sqloptz:append-only}, or
     * {@code @sqloptz:phi}) are active so non-blocking mode never exposes a cold-start fail-open
     * window. Failures are logged and never abort startup.
     *
     * @return number of tagged tables successfully pre-loaded into the cache
     * @since 0.4.0
     */
    public int warmUpTaggedTables() {
        List<String[]> targets = new ArrayList<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(SQL_FIND_TAGGED_TABLES);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                targets.add(new String[]{rs.getString(1), rs.getString(2)});
            }
        } catch (SQLException | RuntimeException e) {
            LOG.warn("failed to warm up @sqloptz-tagged tables: {}", e.getClass().getSimpleName());
            return 0;
        }
        int loadedCount = 0;
        for (String[] target : targets) {
            String normSchema = target[0].toLowerCase(Locale.ROOT);
            String normTable = target[1].toLowerCase(Locale.ROOT);
            Optional<TableMetadata> loaded = loadTableOrNull(normSchema, normTable);
            if (loaded != null && loaded.isPresent()) {
                cacheLoaded(normSchema + ":" + normTable, loaded);
                // Also warm the unqualified name for default search_path lookups.
                cache.put(normTable, new CacheEntry(loaded, System.nanoTime()));
                loadedCount++;
            }
        }
        if (loadedCount > 0) {
            LOG.info("pre-loaded {} @sqloptz-tagged table(s) into metadata cache", loadedCount);
        }
        return loadedCount;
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
                return readTableOid(ps);
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(SQL_FIND_TABLE_IN_SEARCH_PATH)) {
            ps.setString(1, table);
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
