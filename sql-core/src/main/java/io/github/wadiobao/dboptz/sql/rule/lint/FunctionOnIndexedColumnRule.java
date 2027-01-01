package io.github.wadiobao.dboptz.sql.rule.lint;

import io.github.wadiobao.dboptz.sql.api.FunctionOnColumnRef;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.util.Optional;

/**
 * Advises against wrapping an indexed column in a function or non-sargable arithmetic/concat/cast
 * expression inside a {@code WHERE} or {@code JOIN ON} predicate (for example
 * {@code WHERE LOWER(email) = ?}, {@code WHERE DATE_TRUNC('day', created_at) = ?},
 * {@code WHERE price + 10 > ?}, or {@code WHERE id::text = ?}).
 *
 * <p>Wrapping a column in a function or operator makes the predicate non-sargable and prevents
 * PostgreSQL from using a standard B-tree index leading with that column. If the table already
 * defines a matching functional/expression index, no finding is reported.
 *
 * @since 0.1.0
 */
public final class FunctionOnIndexedColumnRule implements SqlRule {

    @Override
    public String id() {
        return "LINT_FUNCTION_ON_INDEXED_COLUMN";
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.LINT;
    }

    @Override
    public int order() {
        return 130;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata metadata = context.schemaMetadata();
        if (metadata == SchemaMetadata.EMPTY) {
            return RuleResult.pass();
        }
        for (StatementInfo statement : context.info().statements()) {
            for (FunctionOnColumnRef ref : statement.functionsOnColumns()) {
                RuleResult hit = checkRef(metadata, statement, ref, false);
                if (hit != null) {
                    return hit;
                }
            }
            for (QueryScopeInfo scope : statement.scopes()) {
                for (FunctionOnColumnRef ref : scope.nonSargableExprColumns()) {
                    RuleResult hit = checkRef(metadata, statement, ref, true);
                    if (hit != null) {
                        return hit;
                    }
                }
            }
        }
        return RuleResult.pass();
    }

    private static RuleResult checkRef(
            SchemaMetadata metadata,
            StatementInfo statement,
            FunctionOnColumnRef ref,
            boolean operatorExpr) {
        Optional<TableMetadata> tableOpt = resolveTable(metadata, statement, ref);
        if (tableOpt.isEmpty()) {
            return null;
        }
        TableMetadata table = tableOpt.get();
        if (table.hasExpressionIndex(ref.normalizedExpression())) {
            // Covered by an existing functional/expression index; no false positive.
            return null;
        }
        if (table.hasBtreeLeadingIndex(ref.column())) {
            if (operatorExpr) {
                return RuleResult.report(
                        Severity.WARN,
                        "non-sargable expression '" + ref.normalizedExpression()
                                + "' wraps indexed column '" + ref.column()
                                + "' on table '" + table.tableName() + "', preventing B-tree index usage",
                        "Move arithmetic or type casting to the parameter/literal side so '"
                                + ref.column() + "' remains bare, or add an expression index on ("
                                + ref.normalizedExpression() + ")");
            }
            return RuleResult.report(
                    Severity.WARN,
                    "function '" + ref.functionName() + "' wraps indexed column '" + ref.column()
                            + "' on table '" + table.tableName() + "', preventing B-tree index usage",
                    "Rewrite as a sargable range predicate, or add an expression index on "
                            + ref.normalizedExpression());
        }
        return null;
    }

    private static Optional<TableMetadata> resolveTable(
            SchemaMetadata metadata,
            StatementInfo statement,
            FunctionOnColumnRef ref) {
        if (ref.table() != null) {
            return metadata.findTable(ref.table());
        }
        if (statement.tables().size() == 1) {
            return metadata.findTable(statement.tables().iterator().next());
        }
        // Multiple tables and unqualified column: find a unique table that owns the column.
        TableMetadata match = null;
        for (String tableName : statement.tables()) {
            Optional<TableMetadata> candidate = metadata.findTable(tableName);
            if (candidate.isPresent() && candidate.get().columns().containsKey(ref.column())) {
                if (match != null) {
                    return Optional.empty(); // ambiguous
                }
                match = candidate.get();
            }
        }
        return Optional.ofNullable(match);
    }
}
