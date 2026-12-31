package io.github.wadiobao.dboptz.sql.api.dialect;

import io.github.wadiobao.dboptz.sql.api.ParamType;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Built-in ANSI/generic {@link SqlDialect} fallback used when no database-specific dialect module
 * is present on the classpath or when an unrecognised JDBC driver is connected.
 *
 * @since 0.5.0
 */
public final class GenericSqlDialect implements SqlDialect {

    public static final GenericSqlDialect INSTANCE = new GenericSqlDialect();

    private static final Set<String> SYSTEM_SCHEMAS = Set.of(
            "information_schema",
            "pg_catalog",
            "pg_toast",
            "pg_temp",
            "performance_schema",
            "mysql",
            "sys");

    private static final Set<String> SYSTEM_PREFIXES = Set.of("pg_");

    private static final Set<String> AMPLIFYING_FUNCTIONS = Set.of(
            "generate_series",
            "generate_subscripts",
            "unnest",
            "array_fill",
            "string_to_table",
            "repeat",
            "lpad",
            "rpad",
            "regexp_match",
            "regexp_matches",
            "regexp_replace",
            "regexp_split_to_array",
            "regexp_split_to_table",
            "json_array_elements",
            "json_array_elements_text",
            "jsonb_array_elements",
            "jsonb_array_elements_text",
            "json_each",
            "json_each_text",
            "jsonb_each",
            "jsonb_each_text",
            "pg_sleep",
            "pg_sleep_for",
            "pg_sleep_until",
            "sleep",
            "benchmark",
            "pg_read_file",
            "pg_read_binary_file",
            "pg_ls_dir",
            "pg_stat_file",
            "lo_import",
            "lo_export",
            "dblink",
            "dblink_exec",
            "query_to_xml",
            "xmlparse",
            "load_file");

    private static final Set<String> ORDER_SENSITIVE_AGGREGATES = Set.of(
            "array_agg",
            "string_agg",
            "group_concat",
            "json_agg",
            "jsonb_agg",
            "json_arrayagg",
            "json_object_agg",
            "jsonb_object_agg",
            "xmlagg");

    private GenericSqlDialect() {
    }

    @Override
    public String id() {
        return "generic";
    }

    @Override
    public String displayName() {
        return "SQL";
    }

    @Override
    public int priority() {
        return -100;
    }

    @Override
    public boolean matchesProductName(String databaseProductName) {
        return true;
    }

    @Override
    public String parserDialectKey() {
        return "generic";
    }

    @Override
    public boolean isIndexBreakingCast(String columnDataType, ParamType supplied) {
        if (columnDataType == null || supplied == null) {
            return false;
        }
        String t = columnDataType.trim().toLowerCase(Locale.ROOT);
        int paren = t.indexOf('(');
        if (paren > 0) {
            t = t.substring(0, paren).trim();
        }
        if (t.endsWith("[]")) {
            return false;
        }

        if (isTextual(t)) {
            return supplied == ParamType.INTEGER
                    || supplied == ParamType.DECIMAL
                    || supplied == ParamType.BOOLEAN
                    || supplied == ParamType.DATE
                    || supplied == ParamType.TIME
                    || supplied == ParamType.TIMESTAMP;
        }
        if (isNumeric(t)) {
            return supplied == ParamType.STRING
                    || supplied == ParamType.BOOLEAN
                    || supplied == ParamType.UUID
                    || supplied == ParamType.DATE
                    || supplied == ParamType.TIMESTAMP;
        }
        if ("uuid".equals(t)) {
            return supplied == ParamType.STRING
                    || supplied == ParamType.INTEGER
                    || supplied == ParamType.DECIMAL;
        }
        if (isTemporal(t)) {
            return supplied == ParamType.STRING
                    || supplied == ParamType.INTEGER
                    || supplied == ParamType.DECIMAL;
        }
        if ("boolean".equals(t) || "bool".equals(t)) {
            return supplied == ParamType.STRING
                    || supplied == ParamType.INTEGER
                    || supplied == ParamType.DECIMAL;
        }
        return false;
    }

    @Override
    public boolean areIncompatibleJoinTypes(String leftColumnType, String rightColumnType) {
        String leftFamily = typeFamily(leftColumnType);
        String rightFamily = typeFamily(rightColumnType);
        return leftFamily != null && rightFamily != null && !leftFamily.equals(rightFamily);
    }

    private static String typeFamily(String rawType) {
        if (rawType == null || rawType.isBlank()) {
            return null;
        }
        String t = rawType.trim().toLowerCase(Locale.ROOT);
        int paren = t.indexOf('(');
        if (paren > 0) {
            t = t.substring(0, paren).trim();
        }
        if (t.endsWith("[]")) {
            return null;
        }
        if (isTextual(t)) {
            return "TEXTUAL";
        }
        if (isNumeric(t)) {
            return "NUMERIC";
        }
        if ("uuid".equals(t)) {
            return "UUID";
        }
        if (isTemporal(t)) {
            return "TEMPORAL";
        }
        if ("boolean".equals(t) || "bool".equals(t)) {
            return "BOOLEAN";
        }
        return null;
    }

    @Override
    public String createIndexDdl(String tableName, List<String> columns) {
        String cols = String.join(", ", columns);
        return "CREATE INDEX idx_" + tableName + "_" + String.join("_", columns)
                + " ON " + tableName + " (" + cols + ")";
    }

    @Override
    public String largeInListSuggestion() {
        return "Chunk large IN lists, use a temporary table JOIN, or bind a dialect array parameter "
                + "to improve planning and avoid statement cache fragmentation";
    }

    @Override
    public Set<String> systemCatalogSchemas() {
        return SYSTEM_SCHEMAS;
    }

    @Override
    public Set<String> systemCatalogTablePrefixes() {
        return SYSTEM_PREFIXES;
    }

    @Override
    public Set<String> amplifyingFunctions() {
        return AMPLIFYING_FUNCTIONS;
    }

    @Override
    public Set<String> orderSensitiveAggregates() {
        return ORDER_SENSITIVE_AGGREGATES;
    }

    private static boolean isTextual(String t) {
        return t.equals("text")
                || t.equals("character varying")
                || t.equals("varchar")
                || t.equals("nvarchar")
                || t.equals("character")
                || t.equals("char")
                || t.equals("nchar")
                || t.equals("bpchar")
                || t.equals("citext");
    }

    private static boolean isNumeric(String t) {
        return t.equals("tinyint") || t.equals("smallint") || t.equals("int2")
                || t.equals("mediumint")
                || t.equals("integer") || t.equals("int4") || t.equals("int")
                || t.equals("bigint") || t.equals("int8")
                || t.equals("numeric") || t.equals("decimal")
                || t.equals("real") || t.equals("float") || t.equals("float4")
                || t.equals("double") || t.equals("double precision") || t.equals("float8");
    }

    private static boolean isTemporal(String t) {
        return t.equals("date")
                || t.equals("datetime")
                || t.startsWith("timestamp")
                || t.equals("time")
                || t.startsWith("time ");
    }
}
