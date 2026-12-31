package io.github.wadiobao.dboptz.sql.rule.lint;

import io.github.wadiobao.dboptz.sql.api.ColumnComparisonRef;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.JoinKeyPair;
import io.github.wadiobao.dboptz.sql.api.ParamHints;
import io.github.wadiobao.dboptz.sql.api.ParamType;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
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
                if (context.dialect().isIndexBreakingCast(colMeta.dataType(), supplied)) {
                    boolean indexed = tableMeta.isIndexedColumn(colMeta.name());
                    String indexNote = indexed ? " (column is indexed; B-tree index may be bypassed)" : "";
                    String dialectName = context.dialect().displayName();
                    return RuleResult.report(
                            Severity.WARN,
                            "Implicit type mismatch on '" + tableMeta.tableName() + "." + colMeta.name()
                                    + "' (" + dialectName + " type '" + colMeta.dataType() + "' compared with "
                                    + supplied + ")" + indexNote,
                            "Bind a parameter matching " + dialectName + " type '" + colMeta.dataType()
                                    + "' or explicitly cast the parameter rather than the column");
                }
            }

            // Cross-family JOIN key mismatch (e.g. varchar = bigint or text = uuid).
            for (QueryScopeInfo scope : stmt.scopes()) {
                if (scope.joinKeyPairs().isEmpty()) {
                    continue;
                }
                for (JoinKeyPair pair : scope.joinKeyPairs()) {
                    if (multiCache == null) {
                        multiCache = new java.util.HashMap<>(4);
                    }
                    TableMetadata leftTable = resolveScopeTable(schema, scope, pair.left(), multiCache);
                    TableMetadata rightTable = resolveScopeTable(schema, scope, pair.right(), multiCache);
                    if (leftTable == null || rightTable == null) {
                        continue;
                    }
                    ColumnMetadata leftCol = leftTable.columns().get(pair.left().column().toLowerCase(Locale.ROOT));
                    ColumnMetadata rightCol = rightTable.columns().get(pair.right().column().toLowerCase(Locale.ROOT));
                    if (leftCol == null || rightCol == null) {
                        continue;
                    }
                    if (context.dialect().areIncompatibleJoinTypes(leftCol.dataType(), rightCol.dataType())) {
                        String dialectName = context.dialect().displayName();
                        return RuleResult.report(
                                Severity.WARN,
                                "Incompatible JOIN key types between '" + leftTable.tableName() + "." + leftCol.name()
                                        + "' (" + leftCol.dataType() + ") and '" + rightTable.tableName() + "."
                                        + rightCol.name() + "' (" + rightCol.dataType() + ") on " + dialectName
                                        + ", forcing an implicit cast that prevents index-backed joins",
                                "Align the column data types across both joined tables or cast only the non-indexed side");
                    }
                }
            }
        }
        return RuleResult.pass();
    }

    private static TableMetadata resolveScopeTable(
            SchemaMetadata schema,
            QueryScopeInfo scope,
            ColumnRef ref,
            java.util.Map<String, Optional<TableMetadata>> cache) {
        if (ref == null || ref.table() == null) {
            return null;
        }
        String baseTable = scope.tableInstances().getOrDefault(ref.table(), ref.table());
        return cache.computeIfAbsent(baseTable, schema::findTable).orElse(null);
    }

    static boolean isIndexBreakingCast(String dataType, ParamType supplied) {
        return io.github.wadiobao.dboptz.sql.api.dialect.GenericSqlDialect.INSTANCE
                .isIndexBreakingCast(dataType, supplied);
    }
}
