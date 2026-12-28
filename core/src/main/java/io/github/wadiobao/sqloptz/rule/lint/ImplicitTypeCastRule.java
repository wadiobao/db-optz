package io.github.wadiobao.sqloptz.rule.lint;

import io.github.wadiobao.sqloptz.api.ColumnComparisonRef;
import io.github.wadiobao.sqloptz.api.ParamHints;
import io.github.wadiobao.sqloptz.api.ParamType;
import io.github.wadiobao.sqloptz.api.RuleCategory;
import io.github.wadiobao.sqloptz.api.RuleContext;
import io.github.wadiobao.sqloptz.api.RuleResult;
import io.github.wadiobao.sqloptz.api.Severity;
import io.github.wadiobao.sqloptz.api.SqlRule;
import io.github.wadiobao.sqloptz.api.StatementInfo;
import io.github.wadiobao.sqloptz.api.metadata.ColumnMetadata;
import io.github.wadiobao.sqloptz.api.metadata.SchemaMetadata;
import io.github.wadiobao.sqloptz.api.metadata.TableMetadata;
import java.util.Locale;
import java.util.Optional;

/**
 * Detects implicit type mismatches between a PostgreSQL column type (from {@link SchemaMetadata})
 * and a bound JDBC parameter type (from {@link ParamHints}) or SQL literal that can disable B-tree
 * index usage or fail at runtime.
 *
 * <p>Only proven index-breaking/incompatible pairs are flagged (for example comparing a
 * {@code varchar}/{@code text} column against an integer, or comparing a {@code bigint}/{@code uuid}
 * /{@code timestamp} column against a {@code String} without an explicit parameter cast). Safe
 * promotions such as {@code INTEGER -> BIGINT/NUMERIC} or {@code VARCHAR -> TEXT} are never flagged.
 *
 * @since 0.3.0
 */
public final class ImplicitTypeCastRule implements SqlRule {

    @Override
    public String id() {
        return "LINT_IMPLICIT_TYPE_CAST";
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.LINT;
    }

    @Override
    public int order() {
        return 135;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        if (schema == SchemaMetadata.EMPTY) {
            return RuleResult.pass();
        }
        ParamHints hints = context.paramHints();
        for (StatementInfo stmt : context.info().statements()) {
            if (stmt.columnComparisons().isEmpty()) {
                continue;
            }
            String singleTable = stmt.tables().size() == 1 ? stmt.tables().iterator().next() : null;
            Optional<TableMetadata> singleMeta = singleTable != null ? schema.findTable(singleTable) : Optional.empty();
            java.util.Map<String, Optional<TableMetadata>> multiCache = null;

            for (ColumnComparisonRef cmp : stmt.columnComparisons()) {
                ParamType supplied = cmp.paramIndex() != null
                        ? hints.paramType(cmp.paramIndex())
                        : cmp.literalType();
                if (supplied == null || supplied == ParamType.OTHER) {
                    continue;
                }
                Optional<TableMetadata> tableOpt;
                if (cmp.table() == null) {
                    if (singleTable == null) {
                        continue;
                    }
                    tableOpt = singleMeta;
                } else if (cmp.table().equals(singleTable)) {
                    tableOpt = singleMeta;
                } else {
                    if (multiCache == null) {
                        multiCache = new java.util.HashMap<>(4);
                    }
                    tableOpt = multiCache.computeIfAbsent(cmp.table(), schema::findTable);
                }
                if (tableOpt.isEmpty()) {
                    continue;
                }
                TableMetadata tableMeta = tableOpt.get();
                ColumnMetadata colMeta = tableMeta.columns().get(cmp.column().toLowerCase(Locale.ROOT));
                if (colMeta == null) {
                    continue;
                }
                if (isIndexBreakingCast(colMeta.dataType(), supplied)) {
                    boolean indexed = tableMeta.isIndexedColumn(colMeta.name());
                    String indexNote = indexed ? " (column is indexed; B-tree index may be bypassed)" : "";
                    return RuleResult.report(
                            Severity.WARN,
                            "Implicit type mismatch on '" + tableMeta.tableName() + "." + colMeta.name()
                                    + "' (PostgreSQL type '" + colMeta.dataType() + "' compared with "
                                    + supplied + ")" + indexNote,
                            "Bind a parameter matching PostgreSQL type '" + colMeta.dataType()
                                    + "' or explicitly cast the parameter rather than the column");
                }
            }
        }
        return RuleResult.pass();
    }

    static boolean isIndexBreakingCast(String pgDataType, ParamType supplied) {
        if (pgDataType == null || supplied == null) {
            return false;
        }
        String t = pgDataType.trim().toLowerCase(Locale.ROOT);
        // Strip length/precision suffix e.g. character varying(255) -> character varying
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

    private static boolean isTextual(String t) {
        return t.equals("text")
                || t.equals("character varying")
                || t.equals("varchar")
                || t.equals("character")
                || t.equals("char")
                || t.equals("bpchar")
                || t.equals("citext");
    }

    private static boolean isNumeric(String t) {
        return t.equals("smallint") || t.equals("int2")
                || t.equals("integer") || t.equals("int4") || t.equals("int")
                || t.equals("bigint") || t.equals("int8")
                || t.equals("numeric") || t.equals("decimal")
                || t.equals("real") || t.equals("float4")
                || t.equals("double precision") || t.equals("float8");
    }

    private static boolean isTemporal(String t) {
        return t.equals("date")
                || t.startsWith("timestamp")
                || t.startsWith("time ");
    }
}
