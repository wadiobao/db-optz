package io.github.wadiobao.dboptz.demo;

import io.github.wadiobao.dboptz.kernel.api.metadata.SemanticTagParser;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * Reads live PostgreSQL {@code pg_catalog} metadata (columns, types, nullability, indexes,
 * foreign keys, index coverage, {@code @sqloptz:*} semantic tags, and sample rows) directly from
 * the unwrapped raw {@link DataSource} so schema inspection never triggers demo guard findings.
 */
@Component
public class DemoSchemaInspector {

    private static final List<String> DEMO_TABLES =
            List.of("customers", "orders", "ledger_entries", "big_events", "plans");

    private final DataSource rawDataSource;

    public DemoSchemaInspector(DataSource dataSource) {
        this.rawDataSource = SqlTraceRecorder.unwrapRaw(dataSource);
    }

    /** Returns full live schema introspection for all demo tables in {@code public}. */
    public Map<String, Object> inspectSchema() throws Exception {
        List<Map<String, Object>> tables = new ArrayList<>();
        try (Connection conn = rawDataSource.getConnection()) {
            String searchPath = querySearchPath(conn);
            for (String tableName : DEMO_TABLES) {
                Map<String, Object> table = inspectTable(conn, tableName);
                if (table != null) {
                    tables.add(table);
                }
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("schema", "public");
            result.put("searchPath", searchPath);
            result.put("tables", tables);
            return result;
        }
    }

    private static String querySearchPath(Connection conn) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement("SELECT array_to_string(current_schemas(false), ', ')");
                ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : "public";
        }
    }

    private static Map<String, Object> inspectTable(Connection conn, String tableName) throws Exception {
        long oid;
        long estimatedRows;
        String tableComment;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT c.oid,
                       GREATEST(c.reltuples::bigint, pg_stat_get_live_tuples(c.oid)) AS row_est,
                       obj_description(c.oid, 'pg_class') AS tbl_comment
                FROM pg_class c
                JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = 'public' AND c.relname = ? AND c.relkind IN ('r', 'p')
                """)) {
            ps.setString(1, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                oid = rs.getLong("oid");
                estimatedRows = rs.getLong("row_est");
                tableComment = rs.getString("tbl_comment");
            }
        }

        // Primary key columns
        Set<String> pkColumns = new LinkedHashSet<>();
        List<Map<String, Object>> indexes = new ArrayList<>();
        List<List<String>> indexLeadingCols = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT ic.relname AS idx_name,
                       i.indisprimary,
                       i.indisunique,
                       pg_get_indexdef(i.indexrelid) AS idx_def,
                       ARRAY(
                           SELECT a.attname
                           FROM unnest(i.indkey::int2[]) WITH ORDINALITY AS k(attnum, ord)
                           JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = k.attnum
                           ORDER BY k.ord
                       ) AS cols
                FROM pg_index i
                JOIN pg_class ic ON ic.oid = i.indexrelid
                WHERE i.indrelid = ? AND i.indisvalid
                ORDER BY i.indisprimary DESC, ic.relname
                """)) {
            ps.setLong(1, oid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    List<String> cols = readStringArray(rs.getArray("cols"));
                    boolean isPrimary = rs.getBoolean("indisprimary");
                    if (isPrimary) {
                        pkColumns.addAll(cols);
                    }
                    indexLeadingCols.add(cols);
                    Map<String, Object> idx = new LinkedHashMap<>();
                    idx.put("name", rs.getString("idx_name"));
                    idx.put("primary", isPrimary);
                    idx.put("unique", rs.getBoolean("indisunique"));
                    idx.put("columns", cols);
                    idx.put("definition", rs.getString("idx_def"));
                    indexes.add(idx);
                }
            }
        }

        // Foreign keys + check whether leading index covers FK column(s)
        List<Map<String, Object>> foreignKeys = new ArrayList<>();
        Map<String, String> fkTargetByColumn = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT con.conname,
                       ref.relname AS ref_table,
                       ARRAY(
                           SELECT a.attname
                           FROM unnest(con.conkey) WITH ORDINALITY AS k(attnum, ord)
                           JOIN pg_attribute a ON a.attrelid = con.conrelid AND a.attnum = k.attnum
                           ORDER BY k.ord
                       ) AS fk_cols,
                       ARRAY(
                           SELECT a.attname
                           FROM unnest(con.confkey) WITH ORDINALITY AS k(attnum, ord)
                           JOIN pg_attribute a ON a.attrelid = con.confrelid AND a.attnum = k.attnum
                           ORDER BY k.ord
                       ) AS ref_cols
                FROM pg_constraint con
                JOIN pg_class ref ON ref.oid = con.confrelid
                WHERE con.conrelid = ? AND con.contype = 'f'
                ORDER BY con.conname
                """)) {
            ps.setLong(1, oid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    List<String> fkCols = readStringArray(rs.getArray("fk_cols"));
                    List<String> refCols = readStringArray(rs.getArray("ref_cols"));
                    String refTable = rs.getString("ref_table");
                    boolean covered = indexLeadingCols.stream().anyMatch(idxCols ->
                            idxCols.size() >= fkCols.size() && idxCols.subList(0, fkCols.size()).equals(fkCols));
                    Map<String, Object> fk = new LinkedHashMap<>();
                    fk.put("name", rs.getString("conname"));
                    fk.put("columns", fkCols);
                    fk.put("referencesTable", refTable);
                    fk.put("referencesColumns", refCols);
                    fk.put("indexed", covered);
                    foreignKeys.add(fk);
                    if (fkCols.size() == 1 && refCols.size() == 1) {
                        fkTargetByColumn.put(fkCols.get(0), refTable + "(" + refCols.get(0) + ")");
                    }
                }
            }
        }

        // Columns + COMMENT ON COLUMN semantic tags
        List<Map<String, Object>> columns = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT a.attnum,
                       a.attname,
                       format_type(a.atttypid, a.atttypmod) AS pg_type,
                       a.attnotnull,
                       col_description(a.attrelid, a.attnum) AS col_comment
                FROM pg_attribute a
                WHERE a.attrelid = ? AND a.attnum > 0 AND NOT a.attisdropped
                ORDER BY a.attnum
                """)) {
            ps.setLong(1, oid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String colName = rs.getString("attname");
                    String colComment = rs.getString("col_comment");
                    Map<String, String> tags = SemanticTagParser.parse(colComment);
                    Map<String, Object> col = new LinkedHashMap<>();
                    col.put("position", rs.getInt("attnum"));
                    col.put("name", colName);
                    col.put("type", rs.getString("pg_type"));
                    col.put("notNull", rs.getBoolean("attnotnull"));
                    col.put("primaryKey", pkColumns.contains(colName));
                    col.put("foreignKey", fkTargetByColumn.getOrDefault(colName, ""));
                    col.put("comment", colComment == null ? "" : colComment);
                    col.put("semanticTags", formatTags(tags));
                    columns.add(col);
                }
            }
        }

        // Sample rows (safe fixed allowlisted table names only)
        List<Map<String, Object>> sampleRows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM " + tableName + " LIMIT 5");
                ResultSet rs = ps.executeQuery()) {
            ResultSetMetaData meta = rs.getMetaData();
            int colCount = meta.getColumnCount();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= colCount; i++) {
                    Object val = rs.getObject(i);
                    row.put(meta.getColumnLabel(i), val == null ? null : String.valueOf(val));
                }
                sampleRows.add(row);
            }
        }

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("name", tableName);
        table.put("estimatedRows", estimatedRows);
        table.put("comment", tableComment == null ? "" : tableComment);
        table.put("semanticTags", formatTags(SemanticTagParser.parse(tableComment)));
        table.put("columns", columns);
        table.put("indexes", indexes);
        table.put("foreignKeys", foreignKeys);
        table.put("sampleRows", sampleRows);
        return table;
    }

    private static List<String> formatTags(Map<String, String> parsed) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, String> e : parsed.entrySet()) {
            out.add(e.getValue() == null || e.getValue().isEmpty()
                    ? "@dboptz:" + e.getKey()
                    : "@dboptz:" + e.getKey() + "(" + e.getValue() + ")");
        }
        return out;
    }

    private static List<String> readStringArray(Array sqlArray) throws Exception {
        if (sqlArray == null) {
            return List.of();
        }
        Object raw = sqlArray.getArray();
        if (raw instanceof Object[] arr) {
            List<String> list = new ArrayList<>(arr.length);
            for (Object o : arr) {
                if (o != null) {
                    list.add(String.valueOf(o));
                }
            }
            return list;
        }
        return List.of();
    }
}
