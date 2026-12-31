package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;

/**
 * Advises when a CTE creates an optimization fence in PostgreSQL 12–17 — specifically when a CTE
 * is explicitly marked {@code AS MATERIALIZED} or referenced {@code >= 2} times (which causes
 * PostgreSQL to materialize the CTE by default, blocking outer predicate pushdown).
 *
 * <p>Never flags plain single-reference non-recursive CTEs, which PostgreSQL 12–17 automatically
 * inlines.
 *
 * @since 0.6.0
 */
public final class CteOptimizationFenceRule implements SqlRule {

    public static final String RULE_ID = "OPT_CTE_OPTIMIZATION_FENCE";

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
        return 260;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        for (StatementInfo stmt : context.info().statements()) {
            if (stmt.hasOptimizerFlag(StatementInfo.FLAG_MATERIALIZED_CTE)) {
                return RuleResult.report(
                        Severity.WARN,
                        "CTE explicitly specifies AS MATERIALIZED, creating an optimization fence that blocks outer WHERE pushdown",
                        "Remove AS MATERIALIZED (or use AS NOT MATERIALIZED) unless materialization is intentionally required");
            }
            if (stmt.hasOptimizerFlag(StatementInfo.FLAG_MULTI_REF_CTE) && !stmt.complexity().hasRecursiveCte()) {
                return RuleResult.report(
                        Severity.WARN,
                        "Non-recursive CTE is referenced multiple times; PostgreSQL materializes multi-ref CTEs by default, "
                                + "preventing outer filter pushdown",
                        "Push selective WHERE predicates inside the CTE or annotate WITH cte AS NOT MATERIALIZED (...) if selective");
            }
        }
        return RuleResult.pass();
    }
}
