package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.FunctionOnColumnRef;
import io.github.wadiobao.dboptz.sql.api.JoinKeyPair;
import io.github.wadiobao.dboptz.sql.api.LeftJoinInfo;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;

/**
 * Advises when a {@code SELECT COUNT(DISTINCT ...)} query performs a {@code LEFT JOIN} whose
 * right-hand table is not filtered in {@code WHERE} — the classic Spring Data {@code Page<T>}
 * auto-generated count query that PostgreSQL's {@code analyzejoins.c} cannot prune on 1:N joins.
 *
 * @since 0.6.0
 */
public final class RedundantCountJoinRule implements SqlRule {

    public static final String RULE_ID = "OPT_REDUNDANT_COUNT_JOIN";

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
        return 240;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        for (StatementInfo stmt : context.info().statements()) {
            for (QueryScopeInfo scope : stmt.scopes()) {
                if (!scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_COUNT_DISTINCT) || scope.leftJoins().isEmpty()) {
                    continue;
                }
                for (LeftJoinInfo lj : scope.leftJoins()) {
                    if (lj.hasBoundOnFilter()) {
                        continue;
                    }
                    if (!isReferencedInFilters(lj, scope, stmt)) {
                        String target = SqlOptimizerSupport.sanitize(
                                lj.rightTable() != null ? lj.rightTable() : lj.rightInstanceKey());
                        return RuleResult.report(
                                Severity.WARN,
                                "COUNT(DISTINCT ...) includes unfiltered LEFT JOIN on '" + target
                                        + "', forcing join materialization and distinct hashing that PostgreSQL cannot prune",
                                "Provide an explicit countQuery (e.g. Spring Data @Query(countQuery = ...)) "
                                        + "omitting the unreferenced LEFT JOIN");
                    }
                }
            }
        }
        return RuleResult.pass();
    }

    private static boolean isReferencedInFilters(LeftJoinInfo lj, QueryScopeInfo scope, StatementInfo stmt) {
        String key = lj.rightInstanceKey();
        String base = lj.rightTable();
        for (ColumnRef ref : scope.conjunctiveFilterColumns()) {
            if (SqlOptimizerSupport.matchesInstance(ref, key, base, scope.tableInstances())) {
                return true;
            }
        }
        // Covers all WHERE filters (anti-joins `WHERE r.id IS NULL`, LIKE, NOT BETWEEN, OR, functions)
        // without accidentally matching the LEFT JOIN's own ON join-key columns.
        for (ColumnRef ref : scope.whereFilterColumns()) {
            if (SqlOptimizerSupport.matchesInstance(ref, key, base, scope.tableInstances())) {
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
        return false;
    }
}
