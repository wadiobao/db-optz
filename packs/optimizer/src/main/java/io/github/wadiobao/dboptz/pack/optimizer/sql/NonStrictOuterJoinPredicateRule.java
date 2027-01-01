package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;

/**
 * Advises when a {@code WHERE} clause applies a non-strict predicate ({@code COALESCE},
 * {@code IS NOT DISTINCT FROM}, or {@code CASE}) to a right-hand column of a {@code LEFT JOIN},
 * preventing PostgreSQL's {@code reduce_outer_joins} from simplifying the outer join or pushing
 * the filter below the join.
 *
 * <p>Intentionally ignores strict equality predicates ({@code WHERE r.col = ?}), which PostgreSQL
 * already optimizes via {@code reduce_outer_joins}.
 *
 * @since 0.6.0
 */
public final class NonStrictOuterJoinPredicateRule implements SqlRule {

    public static final String RULE_ID = "OPT_NON_STRICT_OUTER_JOIN_PREDICATE";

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
        return 235;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        for (StatementInfo stmt : context.info().statements()) {
            for (QueryScopeInfo scope : stmt.scopes()) {
                if (scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_NON_STRICT_OUTER_WHERE)) {
                    return RuleResult.report(
                            Severity.WARN,
                            "WHERE applies a non-strict predicate (COALESCE / IS NOT DISTINCT FROM / CASE) to a "
                                    + "LEFT JOIN right-side column, blocking outer-join simplification and filter pushdown",
                            "Use an explicit INNER JOIN with a strict operator (=) when unmatched rows are not needed, "
                                    + "or move the filter into the LEFT JOIN ON clause");
                }
            }
        }
        return RuleResult.pass();
    }
}
