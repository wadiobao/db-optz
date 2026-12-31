package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.NotInSubqueryRef;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.util.Locale;
import java.util.Optional;

/**
 * Advises against {@code col NOT IN (SELECT sub_col FROM ...)} when either side can be {@code NULL}
 * (or lacks an explicit {@code IS NOT NULL} guard in the subquery): under SQL 3-valued logic, a
 * single {@code NULL} causes {@code NOT IN} to return zero rows and prevents PostgreSQL from using
 * a fast {@code Hash Anti Join}.
 *
 * <p>Skips queries where both LHS and RHS are proven {@code NOT NULL} in {@link SchemaMetadata}
 * (or the subquery explicitly filters {@code sub_col IS NOT NULL} and LHS is {@code NOT NULL})
 * with no outer join on the outer query.
 *
 * @since 0.6.0
 */
public final class NotInNullableSubqueryRule implements SqlRule {

    public static final String RULE_ID = "OPT_NOT_IN_NULLABLE_SUBQUERY";

    @Override
    public String id() {
        return RULE_ID;
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.LINT;
    }

    @Override
    public int order() {
        return 255;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        for (StatementInfo stmt : context.info().statements()) {
            if (!stmt.hasOptimizerFlag(StatementInfo.FLAG_NOT_IN_SUBQUERY) || stmt.notInSubqueries().isEmpty()) {
                continue;
            }
            QueryScopeInfo outerScope = stmt.scopes().isEmpty() ? null : stmt.scopes().get(stmt.scopes().size() - 1);
            boolean outerHasOuterJoin = outerScope != null && outerScope.hasOuterJoin();

            for (NotInSubqueryRef ref : stmt.notInSubqueries()) {
                boolean lhsNotNull = !outerHasOuterJoin && isColumnProvenNotNull(
                        ref.lhs() != null ? ref.lhs().table() : null,
                        ref.lhs() != null ? ref.lhs().column() : null,
                        outerScope, stmt, schema);
                boolean rhsNotNull = ref.subqueryHasNotNullGuard()
                        || isSubqueryColumnProvenNotNull(ref.subqueryTable(), ref.subqueryColumn(), schema);

                if (lhsNotNull && rhsNotNull) {
                    continue;
                }
                String target = ref.subqueryTable() != null && ref.subqueryColumn() != null
                        ? SqlOptimizerSupport.sanitize(ref.subqueryTable()) + "."
                                + SqlOptimizerSupport.sanitize(ref.subqueryColumn())
                        : "subquery column";
                return RuleResult.report(
                        Severity.WARN,
                        "NOT IN subquery against potentially nullable '" + target
                                + "' risks 3VL empty-result bugs and blocks PostgreSQL Hash Anti Join",
                        "Rewrite using NOT EXISTS (SELECT 1 FROM ... WHERE ...) or add explicit IS NOT NULL guards");
            }
        }
        return RuleResult.pass();
    }

    private static boolean isColumnProvenNotNull(
            String qualifier, String colName, QueryScopeInfo scope, StatementInfo stmt, SchemaMetadata schema) {
        if (colName == null || schema == SchemaMetadata.EMPTY) {
            return false;
        }
        String table = SqlOptimizerSupport.resolveBaseTable(qualifier, scope, stmt);
        if (table == null) {
            return false;
        }
        Optional<TableMetadata> tmOpt = schema.findTable(table);
        if (tmOpt.isEmpty()) {
            return false;
        }
        ColumnMetadata cm = tmOpt.get().columns().get(colName.toLowerCase(Locale.ROOT));
        return cm != null && !cm.nullable();
    }

    private static boolean isSubqueryColumnProvenNotNull(
            String subTable, String subCol, SchemaMetadata schema) {
        if (subTable == null || subCol == null || schema == SchemaMetadata.EMPTY) {
            return false;
        }
        Optional<TableMetadata> tmOpt = schema.findTable(subTable);
        if (tmOpt.isEmpty()) {
            return false;
        }
        ColumnMetadata cm = tmOpt.get().columns().get(subCol.toLowerCase(Locale.ROOT));
        return cm != null && !cm.nullable();
    }
}
