package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Advises moving non-aggregate filter predicates from {@code HAVING} into {@code WHERE} so
 * PostgreSQL filters rows <em>before</em> grouping and hash/sort aggregation.
 *
 * <p>Skips queries lacking a plain {@code GROUP BY} (where empty-table semantics differ) and skips
 * {@code GROUPING SETS} / {@code ROLLUP} / {@code CUBE} queries (where {@code HAVING} filters
 * synthesized subtotal/grand-total rows).
 *
 * @since 0.6.0
 */
public final class HavingNonAggregateRule implements SqlRule {

    public static final String RULE_ID = "OPT_HAVING_NON_AGGREGATE";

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
        return 270;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        for (StatementInfo stmt : context.info().statements()) {
            if (!stmt.hasOptimizerFlag(StatementInfo.FLAG_HAVING_NON_AGGREGATE)) {
                continue;
            }
            for (QueryScopeInfo scope : stmt.scopes()) {
                if (scope.havingNonAggregateColumns().isEmpty()
                        || scope.groupByColumns().isEmpty()
                        || scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_GROUPING_SETS)) {
                    continue;
                }
                Set<String> groupByColNames = new HashSet<>(scope.groupByColumns().size() * 2);
                for (ColumnRef gbRef : scope.groupByColumns()) {
                    groupByColNames.add(gbRef.column().toLowerCase(Locale.ROOT));
                }
                StringJoiner cols = new StringJoiner(", ");
                boolean matchedGroupByCol = false;
                for (ColumnRef ref : scope.havingNonAggregateColumns()) {
                    String colName = ref.column().toLowerCase(Locale.ROOT);
                    // Only flag HAVING columns that match an actual GROUP BY column (prevents
                    // false positives on SELECT aggregate aliases like `HAVING cnt > 5` on MySQL).
                    if (groupByColNames.contains(colName)) {
                        cols.add(SqlOptimizerSupport.sanitize(colName));
                        matchedGroupByCol = true;
                    }
                }
                if (!matchedGroupByCol) {
                    continue;
                }
                return RuleResult.report(
                        Severity.WARN,
                        "HAVING filters non-aggregate column(s) (" + cols
                                + ") after GROUP BY instead of filtering rows beforehand",
                        "Move non-aggregate filter predicates on GROUP BY columns from HAVING into WHERE "
                                + "to shrink hash/sort aggregation and allow index usage");
            }
        }
        return RuleResult.pass();
    }
}
