package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.FunctionOnColumnRef;
import io.github.wadiobao.dboptz.sql.api.JoinKeyPair;
import io.github.wadiobao.dboptz.sql.api.LeftJoinInfo;
import io.github.wadiobao.dboptz.sql.api.OrderByItem;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;

/**
 * Advises when a {@code LEFT JOIN} target is never referenced in {@code SELECT}, {@code WHERE},
 * {@code ORDER BY}, {@code GROUP BY}, {@code HAVING}, or downstream {@code JOIN ON} clauses.
 *
 * <p>Skips queries containing {@code SELECT *} / {@code t.*} (which implicitly reference joined
 * tables) and {@code COUNT(DISTINCT ...)} queries (handled by {@link RedundantCountJoinRule}).
 *
 * @since 0.6.0
 */
public final class UnusedLeftJoinRule implements SqlRule {

    public static final String RULE_ID = "OPT_UNUSED_LEFT_JOIN";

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
        return 245;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        for (StatementInfo stmt : context.info().statements()) {
            for (QueryScopeInfo scope : stmt.scopes()) {
                if (scope.leftJoins().isEmpty()
                        || scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_SELECT_STAR)
                        || scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_COUNT_DISTINCT)) {
                    continue;
                }
                for (LeftJoinInfo lj : scope.leftJoins()) {
                    if (!isReferencedAnywhere(lj, scope, stmt)) {
                        String target = SqlOptimizerSupport.sanitize(
                                lj.rightTable() != null ? lj.rightTable() : lj.rightInstanceKey());
                        return RuleResult.report(
                                Severity.INFO,
                                "LEFT JOIN on '" + target
                                        + "' is unreferenced in SELECT, WHERE, GROUP BY, HAVING, or ORDER BY",
                                "Remove the unused LEFT JOIN (verify it is not intentionally multiplying rows on a 1:N join)");
                    }
                }
            }
        }
        return RuleResult.pass();
    }

    private static boolean isReferencedAnywhere(LeftJoinInfo lj, QueryScopeInfo scope, StatementInfo stmt) {
        String key = lj.rightInstanceKey();
        String base = lj.rightTable();

        for (ColumnRef ref : scope.projectedColumns()) {
            if (SqlOptimizerSupport.matchesInstance(ref, key, base, scope.tableInstances())) {
                return true;
            }
        }
        for (ColumnRef ref : scope.conjunctiveFilterColumns()) {
            if (SqlOptimizerSupport.matchesInstance(ref, key, base, scope.tableInstances())) {
                return true;
            }
        }
        for (ColumnRef ref : scope.groupByColumns()) {
            if (SqlOptimizerSupport.matchesInstance(ref, key, base, scope.tableInstances())) {
                return true;
            }
        }
        for (ColumnRef ref : scope.havingColumns()) {
            if (SqlOptimizerSupport.matchesInstance(ref, key, base, scope.tableInstances())) {
                return true;
            }
        }
        for (ColumnRef ref : scope.havingNonAggregateColumns()) {
            if (SqlOptimizerSupport.matchesInstance(ref, key, base, scope.tableInstances())) {
                return true;
            }
        }
        for (OrderByItem item : scope.orderByItems()) {
            if (SqlOptimizerSupport.matchesInstance(item.table(), key, base, scope.tableInstances())) {
                return true;
            }
        }
        // Covers all WHERE filters (anti-joins `WHERE r.id IS NULL`, LIKE, NOT BETWEEN, OR, functions).
        for (ColumnRef ref : scope.whereFilterColumns()) {
            if (SqlOptimizerSupport.matchesInstance(ref, key, base, scope.tableInstances())) {
                return true;
            }
        }
        for (ColumnRef ref : stmt.orPredicateColumns()) {
            if (SqlOptimizerSupport.matchesInstance(ref, key, base, scope.tableInstances())) {
                return true;
            }
        }
        for (ColumnRef ref : stmt.negativeFilterColumns()) {
            if (SqlOptimizerSupport.matchesInstance(ref, key, base, scope.tableInstances())) {
                return true;
            }
        }
        for (ColumnRef ref : stmt.ilikeColumns()) {
            if (SqlOptimizerSupport.matchesInstance(ref, key, base, scope.tableInstances())) {
                return true;
            }
        }
        // Check function-wrapped and non-sargable WHERE filters (e.g. WHERE LOWER(r.col) = ? or r.qty * 2 > 10).
        for (FunctionOnColumnRef fnRef : stmt.functionsOnColumns()) {
            if (SqlOptimizerSupport.matchesInstance(fnRef.table(), key, base, scope.tableInstances())) {
                return true;
            }
        }
        for (FunctionOnColumnRef nsRef : scope.nonSargableExprColumns()) {
            if (SqlOptimizerSupport.matchesInstance(nsRef.table(), key, base, scope.tableInstances())) {
                return true;
            }
        }
        // Check if used as a bridge table to another join in the same scope.
        for (JoinKeyPair pair : scope.joinKeyPairs()) {
            if (lj.onKeyPairs().contains(pair)) {
                continue;
            }
            if (SqlOptimizerSupport.matchesInstance(pair.left(), key, base, scope.tableInstances())
                    || SqlOptimizerSupport.matchesInstance(pair.right(), key, base, scope.tableInstances())) {
                return true;
            }
        }
        return false;
    }
}
