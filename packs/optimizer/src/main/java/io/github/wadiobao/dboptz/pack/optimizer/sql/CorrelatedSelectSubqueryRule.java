package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;

/**
 * Advises when a {@code SELECT} list contains a correlated scalar subquery referencing an outer
 * table alias. PostgreSQL 15–17 still does not automatically decorrelate scalar subqueries in
 * {@code SELECT} projections, executing them as an O(N) per-row {@code SubPlan} (SQL-level N+1).
 *
 * <p>Suppresses noise on small top-K queries ({@code LIMIT <= 20}).
 *
 * @since 0.6.0
 */
public final class CorrelatedSelectSubqueryRule implements SqlRule {

    public static final String RULE_ID = "OPT_CORRELATED_SELECT_SUBQUERY";
    public static final long DEFAULT_EXEMPT_LIMIT = 20L;

    private final long exemptLimit;

    /** Creates the rule with default top-K exemption ({@code LIMIT <= 20}). */
    public CorrelatedSelectSubqueryRule() {
        this(DEFAULT_EXEMPT_LIMIT);
    }

    /** Creates the rule with a custom top-K exemption threshold. */
    public CorrelatedSelectSubqueryRule(long exemptLimit) {
        this.exemptLimit = Math.max(0L, exemptLimit);
    }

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
        return 250;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        for (StatementInfo stmt : context.info().statements()) {
            if (!stmt.hasOptimizerFlag(StatementInfo.FLAG_CORRELATED_SELECT_SUBQUERY)) {
                continue;
            }
            Long outerLimit = stmt.complexity().outerLimit();
            if (outerLimit != null && outerLimit <= exemptLimit) {
                continue;
            }
            int count = Math.max(1, stmt.complexity().correlatedSubqueryCount());
            return RuleResult.report(
                    Severity.WARN,
                    "SELECT list contains " + count
                            + " correlated scalar subquery(ies) that PostgreSQL executes per outer row (SubPlan N+1)",
                    "Rewrite using LEFT JOIN LATERAL (...) or a pre-aggregated LEFT JOIN grouped by the join key");
        }
        return RuleResult.pass();
    }
}
