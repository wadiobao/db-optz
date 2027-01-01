package io.github.wadiobao.dboptz.dialect.postgres;

import io.github.wadiobao.dboptz.jdbc.metadata.MetadataDialect;
import io.github.wadiobao.dboptz.kernel.api.metadata.SemanticTagParser;
import io.github.wadiobao.dboptz.kernel.engine.Fingerprints;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.ForeignKeyMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableStatsMetadata;
import java.math.BigDecimal;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * PostgreSQL {@link MetadataDialect} extracting table, column, index (including functional /
 * expression indexes), foreign-key, statistics ({@code reltuples}, {@code pg_stat_get_live_tuples},
 * {@code pg_stat_get_mod_since_analyze}), and {@code @dboptz:*} / {@code @sqloptz:*} comment tags
 * directly from {@code pg_catalog}.
 *
 * @since 0.5.0
 */
public final class PostgresMetadataDialect implements MetadataDialect {

    public static final PostgresMetadataDialect INSTANCE = new PostgresMetadataDialect();

    private static final Logger LOG = LoggerFactory.getLogger(PostgresMetadataDialect.class);

    private static final Pattern PG_TYPE_CAST = Pattern.compile("::[a-z0-9_ ]+");
    private static final Pattern DOUBLE_PAREN = Pattern.compile("\\(\\(([a-z0-9_]+)\\)\\)");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final long PG_STATS_MIN_ROWS = 10_000L;
    private static final int MAX_MCV_ENTRIES = 32;
    private static final int MAX_MCV_ELEMENT_LENGTH = 4_096;

    private static final String SQL_WORK_MEM =
            "SELECT pg_catalog.pg_size_bytes(pg_catalog.current_setting('work_mem'))";

    private static final String SQL_COLUMN_STATS = """
            SELECT attname, avg_width, most_common_vals::text, most_common_freqs
            FROM pg_catalog.pg_stats
            WHERE schemaname = ? AND tablename = ?
            """;

    private static final String SQL_COLUMN_STATS_BULK = """
            SELECT schemaname, tablename, attname, avg_width, most_common_vals::text, most_common_freqs
            FROM pg_catalog.pg_stats
            WHERE (schemaname || '.' || tablename) = ANY(?)
            """;

    private static final String SQL_FIND_TABLE_IN_SCHEMA = """
            SELECT c.oid,
                   n.nspname,
                   c.relname,
                   CASE WHEN c.reltuples < 0 THEN -1 ELSE c.reltuples::bigint END AS est_rows,
                   COALESCE(pg_catalog.pg_stat_get_live_tuples(c.oid), -1) AS live_tuples,
                   COALESCE(pg_catalog.pg_stat_get_mod_since_analyze(c.oid), -1) AS mods_since_analyze,
                   pg_catalog.obj_description(c.oid, 'pg_class') AS table_comment,
                   (c.relkind = 'p') AS is_partitioned
            FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            WHERE LOWER(n.nspname) = ? AND LOWER(c.relname) = ?
              AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
            ORDER BY (n.nspname = ?) DESC, (c.relname = ?) DESC
            LIMIT 1
            """;

    private static final String SQL_FIND_TABLE_IN_SEARCH_PATH = """
            SELECT c.oid,
                   n.nspname,
                   c.relname,
                   CASE WHEN c.reltuples < 0 THEN -1 ELSE c.reltuples::bigint END AS est_rows,
                   COALESCE(pg_catalog.pg_stat_get_live_tuples(c.oid), -1) AS live_tuples,
                   COALESCE(pg_catalog.pg_stat_get_mod_since_analyze(c.oid), -1) AS mods_since_analyze,
                   pg_catalog.obj_description(c.oid, 'pg_class') AS table_comment,
                   (c.relkind = 'p') AS is_partitioned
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

    private static final String SQL_FIND_TAGGED_TABLES_BULK = """
            SELECT DISTINCT ON (c.oid)
                   c.oid,
                   n.nspname,
                   c.relname,
                   CASE WHEN c.reltuples < 0 THEN -1 ELSE c.reltuples::bigint END AS est_rows,
                   COALESCE(pg_catalog.pg_stat_get_live_tuples(c.oid), -1) AS live_tuples,
                   COALESCE(pg_catalog.pg_stat_get_mod_since_analyze(c.oid), -1) AS mods_since_analyze,
                   pg_catalog.obj_description(c.oid, 'pg_class') AS table_comment,
                   sp.ord AS search_path_ord,
                   (c.relkind = 'p') AS is_partitioned
            FROM pg_catalog.pg_description d
            JOIN pg_catalog.pg_class c ON c.oid = d.objoid
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            LEFT JOIN unnest(pg_catalog.current_schemas(false)) WITH ORDINALITY AS sp(nspname, ord)
                   ON sp.nspname = n.nspname
            WHERE d.classoid = 'pg_catalog.pg_class'::regclass
              AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
              AND n.nspname NOT IN ('pg_catalog', 'information_schema')
              AND (LOWER(d.description) LIKE '%@dboptz:%' OR LOWER(d.description) LIKE '%@sqloptz:%')
            ORDER BY c.oid
            LIMIT ?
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

    private static final String SQL_INDEXES_BULK_PG15 = """
            SELECT i.indrelid,
                   ic.relname AS index_name,
                   am.amname AS access_method,
                   i.indisunique,
                   i.indisprimary,
                   k.pos,
                   k.attnum,
                   CASE WHEN k.attnum > 0 THEN a.attname
                        ELSE pg_catalog.pg_get_indexdef(i.indexrelid, k.pos::int, true)
                   END AS key_def,
                   (i.indpred IS NOT NULL) AS is_partial,
                   (k.pos <= i.indnkeyatts) AS is_key,
                   CASE WHEN k.pos <= i.indnkeyatts THEN (i.indoption[(k.pos - 1)::int] & 1) <> 0
                        ELSE false
                   END AS is_desc,
                   oc.opcname AS opclass_name,
                   i.indnullsnotdistinct AS nulls_not_distinct
            FROM pg_catalog.pg_index i
            JOIN pg_catalog.pg_class ic ON ic.oid = i.indexrelid
            JOIN pg_catalog.pg_am am ON am.oid = ic.relam
            CROSS JOIN LATERAL unnest(i.indkey::smallint[]) WITH ORDINALITY AS k(attnum, pos)
            LEFT JOIN pg_catalog.pg_attribute a
                   ON a.attrelid = i.indrelid AND a.attnum = k.attnum AND k.attnum > 0
            LEFT JOIN pg_catalog.pg_opclass oc
                   ON oc.oid = CASE WHEN k.pos <= i.indnkeyatts THEN i.indclass[(k.pos - 1)::int] END
            WHERE i.indrelid = ANY(?)
              AND i.indisvalid
            ORDER BY i.indrelid, ic.relname, k.pos
            """;

    private static final String SQL_INDEXES_BULK_PG14 = """
            SELECT i.indrelid,
                   ic.relname AS index_name,
                   am.amname AS access_method,
                   i.indisunique,
                   i.indisprimary,
                   k.pos,
                   k.attnum,
                   CASE WHEN k.attnum > 0 THEN a.attname
                        ELSE pg_catalog.pg_get_indexdef(i.indexrelid, k.pos::int, true)
                   END AS key_def,
                   (i.indpred IS NOT NULL) AS is_partial,
                   (k.pos <= i.indnkeyatts) AS is_key,
                   CASE WHEN k.pos <= i.indnkeyatts THEN (i.indoption[(k.pos - 1)::int] & 1) <> 0
                        ELSE false
                   END AS is_desc,
                   oc.opcname AS opclass_name,
                   false AS nulls_not_distinct
            FROM pg_catalog.pg_index i
            JOIN pg_catalog.pg_class ic ON ic.oid = i.indexrelid
            JOIN pg_catalog.pg_am am ON am.oid = ic.relam
            CROSS JOIN LATERAL unnest(i.indkey::smallint[]) WITH ORDINALITY AS k(attnum, pos)
            LEFT JOIN pg_catalog.pg_attribute a
                   ON a.attrelid = i.indrelid AND a.attnum = k.attnum AND k.attnum > 0
            LEFT JOIN pg_catalog.pg_opclass oc
                   ON oc.oid = CASE WHEN k.pos <= i.indnkeyatts THEN i.indclass[(k.pos - 1)::int] END
            WHERE i.indrelid = ANY(?)
              AND i.indisvalid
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

    private static final String SQL_INDEXES_PG15 = """
            SELECT ic.relname AS index_name,
                   am.amname AS access_method,
                   i.indisunique,
                   i.indisprimary,
                   k.pos,
                   k.attnum,
                   CASE WHEN k.attnum > 0 THEN a.attname
                        ELSE pg_catalog.pg_get_indexdef(i.indexrelid, k.pos::int, true)
                   END AS key_def,
                   (i.indpred IS NOT NULL) AS is_partial,
                   (k.pos <= i.indnkeyatts) AS is_key,
                   CASE WHEN k.pos <= i.indnkeyatts THEN (i.indoption[(k.pos - 1)::int] & 1) <> 0
                        ELSE false
                   END AS is_desc,
                   oc.opcname AS opclass_name,
                   i.indnullsnotdistinct AS nulls_not_distinct
            FROM pg_catalog.pg_index i
            JOIN pg_catalog.pg_class ic ON ic.oid = i.indexrelid
            JOIN pg_catalog.pg_am am ON am.oid = ic.relam
            CROSS JOIN LATERAL unnest(i.indkey::smallint[]) WITH ORDINALITY AS k(attnum, pos)
            LEFT JOIN pg_catalog.pg_attribute a
                   ON a.attrelid = i.indrelid AND a.attnum = k.attnum AND k.attnum > 0
            LEFT JOIN pg_catalog.pg_opclass oc
                   ON oc.oid = CASE WHEN k.pos <= i.indnkeyatts THEN i.indclass[(k.pos - 1)::int] END
            WHERE i.indrelid = ?
              AND i.indisvalid
            ORDER BY ic.relname, k.pos
            """;

    private static final String SQL_INDEXES_PG14 = """
            SELECT ic.relname AS index_name,
                   am.amname AS access_method,
                   i.indisunique,
                   i.indisprimary,
                   k.pos,
                   k.attnum,
                   CASE WHEN k.attnum > 0 THEN a.attname
                        ELSE pg_catalog.pg_get_indexdef(i.indexrelid, k.pos::int, true)
                   END AS key_def,
                   (i.indpred IS NOT NULL) AS is_partial,
                   (k.pos <= i.indnkeyatts) AS is_key,
                   CASE WHEN k.pos <= i.indnkeyatts THEN (i.indoption[(k.pos - 1)::int] & 1) <> 0
                        ELSE false
                   END AS is_desc,
                   oc.opcname AS opclass_name,
                   false AS nulls_not_distinct
            FROM pg_catalog.pg_index i
            JOIN pg_catalog.pg_class ic ON ic.oid = i.indexrelid
            JOIN pg_catalog.pg_am am ON am.oid = ic.relam
            CROSS JOIN LATERAL unnest(i.indkey::smallint[]) WITH ORDINALITY AS k(attnum, pos)
            LEFT JOIN pg_catalog.pg_attribute a
                   ON a.attrelid = i.indrelid AND a.attnum = k.attnum AND k.attnum > 0
            LEFT JOIN pg_catalog.pg_opclass oc
                   ON oc.oid = CASE WHEN k.pos <= i.indnkeyatts THEN i.indclass[(k.pos - 1)::int] END
            WHERE i.indrelid = ?
              AND i.indisvalid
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

    /** Public no-arg constructor required by {@link java.util.ServiceLoader}. */
    public PostgresMetadataDialect() {
    }

    @Override
    public String dialectId() {
        return "postgresql";
    }

    @Override
    public int priority() {
        return 100;
    }

    @Override
    public boolean matches(String databaseProductName) {
        return PostgresDialect.INSTANCE.matchesProductName(databaseProductName);
    }

    @Override
    public long queryWorkMemBytes(Connection conn) {
        try (PreparedStatement ps = conn.prepareStatement(SQL_WORK_MEM);
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                return rs.getLong(1);
            }
        } catch (SQLException | RuntimeException e) {
            LOG.debug("could not query PostgreSQL work_mem: {}", e.getClass().getSimpleName());
        }
        return -1L;
    }

    @Override
    public Optional<TableMetadata> loadTable(Connection conn, String explicitSchema, String table) throws SQLException {
        TableOid target = resolveTableOid(conn, explicitSchema, table);
        if (target == null) {
            return Optional.empty();
        }
        Map<String, ColumnMetadata> columns = loadColumns(conn, target.oid);
        if (shouldLoadColumnStats(target.stats)) {
            columns = enrichColumnsWithStats(conn, target.schema, target.tableName, columns);
        }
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
                target.semanticTags,
                target.partitioned));
    }

    @Override
    public List<WarmedTable> bulkLoadTaggedTables(Connection conn, int maxTables) throws SQLException {
        List<BulkTableHeader> headers = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SQL_FIND_TAGGED_TABLES_BULK)) {
            ps.setInt(1, maxTables + 1);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    TableStatsMetadata stats = new TableStatsMetadata(rs.getLong(4), rs.getLong(5), rs.getLong(6));
                    Map<String, String> tags = SemanticTagParser.parse(rs.getString(7));
                    Object ordObj = rs.getObject(8);
                    int searchPathOrd = ordObj instanceof Number n ? n.intValue() : Integer.MAX_VALUE;
                    boolean partitioned = safeGetBoolean(rs, 9, false);
                    headers.add(new BulkTableHeader(
                            rs.getLong(1), rs.getString(2), rs.getString(3), stats, tags, searchPathOrd, partitioned));
                }
            }
        }
        if (headers.isEmpty()) {
            return List.of();
        }
        if (headers.size() > maxTables) {
            LOG.error("more than {} tagged tables exist in PostgreSQL; truncating warmup at {} — "
                    + "some tag-driven tables will require lazy loading", maxTables, maxTables);
            headers = new ArrayList<>(headers.subList(0, maxTables));
        }

        Long[] oidArray = new Long[headers.size()];
        for (int i = 0; i < headers.size(); i++) {
            oidArray[i] = headers.get(i).oid;
        }
        Array sqlOids = conn.createArrayOf("bigint", oidArray);
        try {
            Map<Long, Map<String, ColumnMetadata>> colsByOid = loadColumnsBulk(conn, sqlOids);
            Map<Long, List<IndexMetadata>> idxsByOid = loadIndexesBulk(conn, sqlOids);
            Map<Long, List<ForeignKeyMetadata>> outgoingByOid = new HashMap<>();
            Map<Long, List<ForeignKeyMetadata>> incomingByOid = new HashMap<>();
            loadForeignKeysBulk(conn, sqlOids, outgoingByOid, incomingByOid);

            headers.sort((a, b) -> {
                int c = Integer.compare(a.searchPathOrd, b.searchPathOrd);
                if (c != 0) {
                    return c;
                }
                c = a.schema.compareTo(b.schema);
                return c != 0 ? c : a.tableName.compareTo(b.tableName);
            });

            List<String> statsTargets = new ArrayList<>();
            Map<String, Map<String, ColumnMetadata>> colsByTableKey = new HashMap<>(headers.size() * 2);
            for (BulkTableHeader h : headers) {
                if (shouldLoadColumnStats(h.stats)) {
                    String key = h.schema + "." + h.tableName;
                    statsTargets.add(key);
                    colsByTableKey.put(key, colsByOid.getOrDefault(h.oid, Map.of()));
                }
            }
            Map<String, Map<String, ColumnStatsEntry>> bulkStats = statsTargets.isEmpty()
                    ? Map.of()
                    : loadColumnStatsBulk(conn, statsTargets, colsByTableKey);

            List<WarmedTable> result = new ArrayList<>(headers.size());
            for (BulkTableHeader h : headers) {
                Map<String, ColumnMetadata> cols = colsByOid.getOrDefault(h.oid, Map.of());
                Map<String, ColumnStatsEntry> tableColStats = bulkStats.get(h.schema + "." + h.tableName);
                if (tableColStats != null && !cols.isEmpty()) {
                    cols = applyColumnStats(cols, tableColStats);
                }
                List<String> colOrder = new ArrayList<>(cols.keySet());
                List<IndexMetadata> idxs = idxsByOid.getOrDefault(h.oid, List.of());
                List<ForeignKeyMetadata> outFks = outgoingByOid.getOrDefault(h.oid, List.of());
                List<ForeignKeyMetadata> inFks = incomingByOid.getOrDefault(h.oid, List.of());
                TableMetadata tm = new TableMetadata(
                        h.schema.toLowerCase(Locale.ROOT),
                        h.tableName.toLowerCase(Locale.ROOT),
                        cols, colOrder, idxs, h.stats, outFks, inFks, h.semanticTags, h.partitioned);
                result.add(new WarmedTable(tm, h.searchPathOrd < Integer.MAX_VALUE));
            }
            return result;
        } finally {
            try {
                sqlOids.free();
            } catch (SQLException | RuntimeException ignored) {
            }
        }
    }

    private record BulkTableHeader(
            long oid,
            String schema,
            String tableName,
            TableStatsMetadata stats,
            Map<String, String> semanticTags,
            int searchPathOrd,
            boolean partitioned) {
    }

    private record TableOid(
            long oid,
            String schema,
            String tableName,
            TableStatsMetadata stats,
            Map<String, String> semanticTags,
            boolean partitioned) {
    }

    private record ForeignKeyPair(List<ForeignKeyMetadata> outgoing, List<ForeignKeyMetadata> incoming) {
    }

    private static TableOid resolveTableOid(Connection conn, String explicitSchema, String table) throws SQLException {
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
                TableStatsMetadata stats = new TableStatsMetadata(rs.getLong(4), rs.getLong(5), rs.getLong(6));
                Map<String, String> tags = SemanticTagParser.parse(rs.getString(7));
                boolean partitioned = safeGetBoolean(rs, 8, false);
                return new TableOid(rs.getLong(1), rs.getString(2), rs.getString(3), stats, tags, partitioned);
            }
        }
        return null;
    }

    private static boolean safeGetBoolean(ResultSet rs, int columnIndex, boolean defaultValue) {
        try {
            return rs.getBoolean(columnIndex);
        } catch (SQLException | RuntimeException ignored) {
            return defaultValue;
        }
    }

    private static String safeGetString(ResultSet rs, int columnIndex) {
        try {
            return rs.getString(columnIndex);
        } catch (SQLException | RuntimeException ignored) {
            return null;
        }
    }

    private static boolean shouldLoadColumnStats(TableStatsMetadata stats) {
        if (stats == null) {
            return false;
        }
        return stats.estimatedRows() >= PG_STATS_MIN_ROWS || stats.liveTuples() >= PG_STATS_MIN_ROWS;
    }

    private static Map<String, ColumnMetadata> enrichColumnsWithStats(
            Connection conn,
            String schema,
            String tableName,
            Map<String, ColumnMetadata> columns) {
        if (columns.isEmpty()) {
            return columns;
        }
        Map<String, ColumnMetadata> enriched = null;
        try (PreparedStatement ps = conn.prepareStatement(SQL_COLUMN_STATS)) {
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String attname = rs.getString(1);
                    if (attname == null) {
                        continue;
                    }
                    String key = attname.toLowerCase(Locale.ROOT);
                    ColumnMetadata existing = columns.get(key);
                    if (existing == null) {
                        continue;
                    }
                    int avgWidth = rs.getInt(2);
                    if (rs.wasNull()) {
                        avgWidth = -1;
                    }
                    Map<String, Double> mcvHashes = parseHashedMcvFreqs(
                            rs.getString(3), rs.getArray(4), existing.dataType());
                    if (enriched == null) {
                        enriched = new LinkedHashMap<>(columns);
                    }
                    enriched.put(key, new ColumnMetadata(
                            existing.name(),
                            existing.dataType(),
                            existing.nullable(),
                            existing.semanticTags(),
                            avgWidth,
                            mcvHashes));
                }
            }
        } catch (SQLException | RuntimeException e) {
            LOG.debug("could not load pg_stats for {}.{}: {}", schema, tableName, e.getClass().getSimpleName());
        }
        return enriched != null ? enriched : columns;
    }

    /**
     * Parses PostgreSQL {@code pg_stats.most_common_vals::text} and {@code most_common_freqs}
     * into a bounded map of {@code SHA-256(canonicalValue) -> frequency}, ensuring raw table data
     * literals are never retained in memory.
     */
    static Map<String, Double> parseHashedMcvFreqs(String mcvText, Array freqsArray) throws SQLException {
        return parseHashedMcvFreqs(mcvText, freqsArray, null);
    }

    /**
     * Type-aware overload normalizing PostgreSQL {@code boolean} ({@code t}/{@code f} -&gt;
     * {@code true}/{@code false}) and {@code numeric}/{@code decimal} trailing zeros so SHA-256
     * hashes match AST literal hashes produced by {@code StatementAnalyzer}.
     */
    static Map<String, Double> parseHashedMcvFreqs(String mcvText, Array freqsArray, String dataType)
            throws SQLException {
        if (mcvText == null || mcvText.length() < 2 || freqsArray == null) {
            return Map.of();
        }
        Object rawFreqs = freqsArray.getArray();
        if (rawFreqs == null || !rawFreqs.getClass().isArray()) {
            return Map.of();
        }
        List<String> values = parsePgArrayText(mcvText);
        int freqLen = java.lang.reflect.Array.getLength(rawFreqs);
        int limit = Math.min(Math.min(values.size(), freqLen), MAX_MCV_ENTRIES);
        if (limit == 0) {
            return Map.of();
        }
        String normType = dataType == null ? "" : dataType.toLowerCase(Locale.ROOT).trim();
        boolean isBool = "boolean".equals(normType) || "bool".equals(normType);
        boolean isNumeric = normType.startsWith("numeric") || normType.startsWith("decimal");
        Map<String, Double> result = new HashMap<>(limit * 2);
        for (int i = 0; i < limit; i++) {
            String val = values.get(i);
            Object freqObj = java.lang.reflect.Array.get(rawFreqs, i);
            if (val != null && freqObj instanceof Number n) {
                double f = n.doubleValue();
                if (f >= 0.0 && f <= 1.0) {
                    String canonical = canonicalizeMcvLiteral(val.trim(), isBool, isNumeric);
                    result.put(Fingerprints.hash(canonical), f);
                }
            }
        }
        return result.isEmpty() ? Map.of() : result;
    }

    private static String canonicalizeMcvLiteral(String trimmed, boolean isBool, boolean isNumeric) {
        if (isBool) {
            if ("t".equalsIgnoreCase(trimmed)) {
                return "true";
            }
            if ("f".equalsIgnoreCase(trimmed)) {
                return "false";
            }
        } else if (isNumeric) {
            try {
                BigDecimal bd = new BigDecimal(trimmed).stripTrailingZeros();
                return bd.scale() < 0 ? bd.setScale(0).toPlainString() : bd.toPlainString();
            } catch (NumberFormatException ignored) {
                return trimmed;
            }
        }
        return trimmed;
    }

    private record ColumnStatsEntry(int avgWidth, Map<String, Double> mcvHashFreqs) {
    }

    private static Map<String, Map<String, ColumnStatsEntry>> loadColumnStatsBulk(
            Connection conn,
            List<String> schemaDotTables,
            Map<String, Map<String, ColumnMetadata>> colsByTableKey) {
        Map<String, Map<String, ColumnStatsEntry>> result = new HashMap<>();
        Array sqlKeys = null;
        try {
            sqlKeys = conn.createArrayOf("text", schemaDotTables.toArray(String[]::new));
            try (PreparedStatement ps = conn.prepareStatement(SQL_COLUMN_STATS_BULK)) {
                ps.setArray(1, sqlKeys);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String schema = rs.getString(1);
                        String table = rs.getString(2);
                        String attname = rs.getString(3);
                        if (schema == null || table == null || attname == null) {
                            continue;
                        }
                        int avgWidth = rs.getInt(4);
                        if (rs.wasNull()) {
                            avgWidth = -1;
                        }
                        String tableKey = schema + "." + table;
                        String colKey = attname.toLowerCase(Locale.ROOT);
                        Map<String, ColumnMetadata> tableCols = colsByTableKey.get(tableKey);
                        ColumnMetadata colMeta = tableCols != null ? tableCols.get(colKey) : null;
                        String dataType = colMeta != null ? colMeta.dataType() : null;
                        Map<String, Double> mcvHashes = parseHashedMcvFreqs(
                                rs.getString(5), rs.getArray(6), dataType);
                        result.computeIfAbsent(tableKey, k -> new HashMap<>())
                                .put(colKey, new ColumnStatsEntry(avgWidth, mcvHashes));
                    }
                }
            }
        } catch (SQLException | RuntimeException e) {
            LOG.debug("could not bulk-load pg_stats during warmup: {}", e.getClass().getSimpleName());
        } finally {
            if (sqlKeys != null) {
                try {
                    sqlKeys.free();
                } catch (SQLException | RuntimeException ignored) {
                }
            }
        }
        return result;
    }

    private static Map<String, ColumnMetadata> applyColumnStats(
            Map<String, ColumnMetadata> columns, Map<String, ColumnStatsEntry> statsByCol) {
        Map<String, ColumnMetadata> enriched = new LinkedHashMap<>(columns);
        for (Map.Entry<String, ColumnStatsEntry> entry : statsByCol.entrySet()) {
            ColumnMetadata existing = enriched.get(entry.getKey());
            if (existing != null) {
                ColumnStatsEntry s = entry.getValue();
                enriched.put(entry.getKey(), new ColumnMetadata(
                        existing.name(),
                        existing.dataType(),
                        existing.nullable(),
                        existing.semanticTags(),
                        s.avgWidth,
                        s.mcvHashFreqs));
            }
        }
        return enriched;
    }

    /** Parses a 1-D PostgreSQL text array representation (for example {@code {PENDING,"IN PROGRESS",NULL}}). */
    static List<String> parsePgArrayText(String raw) {
        if (raw == null) {
            return List.of();
        }
        String s = raw.trim();
        if (s.length() < 2 || s.charAt(0) != '{' || s.charAt(s.length() - 1) != '}') {
            return List.of();
        }
        if (s.length() == 2) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        int i = 1;
        int end = s.length() - 1;
        while (i < end && out.size() < MAX_MCV_ENTRIES) {
            if (s.charAt(i) == '"') {
                i++;
                StringBuilder sb = new StringBuilder();
                boolean truncated = false;
                while (i < end) {
                    char c = s.charAt(i);
                    if (c == '\\' && i + 1 < end) {
                        if (sb.length() < MAX_MCV_ELEMENT_LENGTH) {
                            sb.append(s.charAt(i + 1));
                        } else {
                            truncated = true;
                        }
                        i += 2;
                    } else if (c == '"') {
                        i++;
                        break;
                    } else {
                        if (sb.length() < MAX_MCV_ELEMENT_LENGTH) {
                            sb.append(c);
                        } else {
                            truncated = true;
                        }
                        i++;
                    }
                }
                out.add(truncated ? null : sb.toString());
                if (i < end && s.charAt(i) == ',') {
                    i++;
                }
            } else {
                int comma = s.indexOf(',', i);
                int tokenEnd = comma < 0 || comma >= end ? end : comma;
                if (tokenEnd - i > MAX_MCV_ELEMENT_LENGTH) {
                    out.add(null);
                } else {
                    String token = s.substring(i, tokenEnd);
                    out.add("NULL".equals(token) ? null : token);
                }
                i = comma < 0 ? end : comma + 1;
            }
        }
        return out;
    }

    private static boolean supportsNullsNotDistinct(Connection conn) {
        try {
            return conn.getMetaData() != null && conn.getMetaData().getDatabaseMajorVersion() >= 15;
        } catch (SQLException | RuntimeException ignored) {
            return false;
        }
    }

    private static Map<String, ColumnMetadata> loadColumns(Connection conn, long tableOid) throws SQLException {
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

    private static List<IndexMetadata> loadIndexes(Connection conn, long tableOid) throws SQLException {
        boolean tryPg15 = supportsNullsNotDistinct(conn);
        try {
            return loadIndexesWithSql(conn, tableOid, tryPg15 ? SQL_INDEXES_PG15 : SQL_INDEXES_PG14);
        } catch (SQLException ex) {
            // Fallback for PostgreSQL-wire-compatible engines (CockroachDB, YugabyteDB) reporting PG15+
            // without pg_index.indnullsnotdistinct (SQLState 42703: undefined_column).
            if (tryPg15 && "42703".equals(ex.getSQLState())) {
                return loadIndexesWithSql(conn, tableOid, SQL_INDEXES_PG14);
            }
            throw ex;
        }
    }

    private static List<IndexMetadata> loadIndexesWithSql(Connection conn, long tableOid, String sql)
            throws SQLException {
        Map<String, IndexBuilder> builders = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, tableOid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String idxName = rs.getString(1);
                    String am = rs.getString(2);
                    boolean unique = rs.getBoolean(3);
                    boolean primary = rs.getBoolean(4);
                    short attnum = rs.getShort(6);
                    String keyDef = rs.getString(7);
                    boolean partial = rs.getBoolean(8);
                    boolean isKey = safeGetBoolean(rs, 9, true);
                    boolean isDesc = safeGetBoolean(rs, 10, false);
                    String opclass = safeGetString(rs, 11);
                    boolean nullsNotDistinct = safeGetBoolean(rs, 12, false);

                    IndexBuilder builder = builders.computeIfAbsent(
                            idxName, n -> new IndexBuilder(n, am, unique, primary, partial, nullsNotDistinct));
                    builder.acceptKeyRow(isKey, attnum, keyDef, isDesc, opclass);
                }
            }
        }
        List<IndexMetadata> result = new ArrayList<>(builders.size());
        for (IndexBuilder b : builders.values()) {
            result.add(b.build());
        }
        return result;
    }

    private static ForeignKeyPair loadForeignKeys(Connection conn, long tableOid) {
        List<ForeignKeyMetadata> outgoing = new ArrayList<>();
        List<ForeignKeyMetadata> incoming = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(SQL_FOREIGN_KEYS)) {
            ps.setLong(1, tableOid);
            ps.setLong(2, tableOid);
            ps.setLong(3, tableOid);
            ps.setLong(4, tableOid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ForeignKeyMetadata fk = new ForeignKeyMetadata(
                            rs.getString(1),
                            rs.getString(2).toLowerCase(Locale.ROOT),
                            rs.getString(3).toLowerCase(Locale.ROOT),
                            readLowerStringArray(rs.getArray(4)),
                            rs.getString(5).toLowerCase(Locale.ROOT),
                            rs.getString(6).toLowerCase(Locale.ROOT),
                            readLowerStringArray(rs.getArray(7)),
                            rs.getBoolean(8));
                    if (rs.getBoolean(9)) {
                        outgoing.add(fk);
                    }
                    if (rs.getBoolean(10)) {
                        incoming.add(fk);
                    }
                }
            }
        } catch (SQLException | RuntimeException e) {
            LOG.debug("could not load foreign keys for oid={}: {}", tableOid, e.getClass().getSimpleName());
        }
        return new ForeignKeyPair(outgoing, incoming);
    }

    private static Map<Long, Map<String, ColumnMetadata>> loadColumnsBulk(Connection conn, Array oids)
            throws SQLException {
        Map<Long, Map<String, ColumnMetadata>> result = new HashMap<>();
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
        boolean tryPg15 = supportsNullsNotDistinct(conn);
        try {
            return loadIndexesBulkWithSql(conn, oids, tryPg15 ? SQL_INDEXES_BULK_PG15 : SQL_INDEXES_BULK_PG14);
        } catch (SQLException ex) {
            if (tryPg15 && "42703".equals(ex.getSQLState())) {
                return loadIndexesBulkWithSql(conn, oids, SQL_INDEXES_BULK_PG14);
            }
            throw ex;
        }
    }

    private static Map<Long, List<IndexMetadata>> loadIndexesBulkWithSql(
            Connection conn, Array oids, String sql) throws SQLException {
        Map<Long, Map<String, IndexBuilder>> buildersByOid = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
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
                    boolean partial = rs.getBoolean(9);
                    boolean isKey = safeGetBoolean(rs, 10, true);
                    boolean isDesc = safeGetBoolean(rs, 11, false);
                    String opclass = safeGetString(rs, 12);
                    boolean nullsNotDistinct = safeGetBoolean(rs, 13, false);
                    Map<String, IndexBuilder> byName = buildersByOid.computeIfAbsent(oid, k -> new LinkedHashMap<>());
                    IndexBuilder builder = byName.computeIfAbsent(
                            idxName, n -> new IndexBuilder(n, am, unique, primary, partial, nullsNotDistinct));
                    builder.acceptKeyRow(isKey, attnum, keyDef, isDesc, opclass);
                }
            }
        }
        Map<Long, List<IndexMetadata>> result = new HashMap<>(buildersByOid.size() * 2);
        for (Map.Entry<Long, Map<String, IndexBuilder>> entry : buildersByOid.entrySet()) {
            List<IndexMetadata> list = new ArrayList<>(entry.getValue().size());
            for (IndexBuilder b : entry.getValue().values()) {
                list.add(b.build());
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
    public static String normalizeExpression(String raw) {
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
        final boolean partial;
        final boolean nullsNotDistinct;
        final List<String> columns = new ArrayList<>();
        final Set<String> expressions = new HashSet<>();
        final List<String> includedColumns = new ArrayList<>();
        final List<Boolean> descendingKeys = new ArrayList<>();
        final List<String> operatorClasses = new ArrayList<>();
        boolean leadingKeyIsExpression;
        int keyOrdinal;

        IndexBuilder(
                String name,
                String accessMethod,
                boolean unique,
                boolean primary,
                boolean partial,
                boolean nullsNotDistinct) {
            this.name = name;
            this.accessMethod = accessMethod;
            this.unique = unique;
            this.primary = primary;
            this.partial = partial;
            this.nullsNotDistinct = nullsNotDistinct;
        }

        void acceptKeyRow(boolean isKey, short attnum, String keyDef, boolean isDesc, String opclass) {
            if (isKey) {
                if (attnum > 0 && keyDef != null) {
                    columns.add(stripQuotes(keyDef).toLowerCase(Locale.ROOT));
                    descendingKeys.add(isDesc);
                    operatorClasses.add(opclass != null ? opclass.toLowerCase(Locale.ROOT) : "");
                } else if (attnum == 0 && keyDef != null) {
                    if (keyOrdinal == 0) {
                        leadingKeyIsExpression = true;
                    }
                    expressions.add(normalizeExpression(keyDef));
                }
                keyOrdinal++;
            } else if (attnum > 0 && keyDef != null) {
                includedColumns.add(stripQuotes(keyDef).toLowerCase(Locale.ROOT));
            }
        }

        IndexMetadata build() {
            return new IndexMetadata(
                    name, accessMethod, columns, expressions, unique, primary, partial,
                    includedColumns, nullsNotDistinct, descendingKeys, operatorClasses, leadingKeyIsExpression);
        }
    }
}
