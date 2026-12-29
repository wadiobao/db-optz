package io.github.wadiobao.dboptz.pack.aisandbox;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.sql.api.QueryComplexity;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;

/**
 * Enforces structural query complexity budgets to protect the database from resource-exhausting
 * LLM-generated or ad-hoc BI SQL (excessive JOINs, Cartesian products, deep subquery nesting,
 * unbounded CTE proliferation, excessive {@code UNION}/{@code INTERSECT}/{@code EXCEPT} chains,
 * and infinite {@code WITH RECURSIVE} loops).
 *
 * @since 0.4.0
 */
public final class ComplexityBudgetRule implements SqlRule {

    public static final int DEFAULT_MAX_JOINS = 4;
    public static final int DEFAULT_MAX_SUBQUERY_DEPTH = 2;
    public static final int DEFAULT_MAX_CTES = 3;
    public static final int DEFAULT_MAX_SET_OPERATIONS = 2;

    private final int maxJoins;
    private final int maxSubqueryDepth;
    private final int maxCtes;
    private final int maxSetOperations;
    private final boolean forbidCartesianJoin;
    private final boolean forbidRecursiveCte;

    public ComplexityBudgetRule(
            int maxJoins,
            int maxSubqueryDepth,
            int maxCtes,
            boolean forbidCartesianJoin,
            boolean forbidRecursiveCte) {
        this(maxJoins, maxSubqueryDepth, maxCtes, DEFAULT_MAX_SET_OPERATIONS,
                forbidCartesianJoin, forbidRecursiveCte);
    }

    /**
     * Full constructor including maximum {@code UNION}/{@code INTERSECT}/{@code EXCEPT} branch cap.
     *
     * @since 0.5.0
     */
    public ComplexityBudgetRule(
            int maxJoins,
            int maxSubqueryDepth,
            int maxCtes,
            int maxSetOperations,
            boolean forbidCartesianJoin,
            boolean forbidRecursiveCte) {
        if (maxJoins < 0 || maxSubqueryDepth < 0 || maxCtes < 0 || maxSetOperations < 0) {
            throw new IllegalArgumentException("complexity limits must be non-negative");
        }
        this.maxJoins = maxJoins;
        this.maxSubqueryDepth = maxSubqueryDepth;
        this.maxCtes = maxCtes;
        this.maxSetOperations = maxSetOperations;
        this.forbidCartesianJoin = forbidCartesianJoin;
        this.forbidRecursiveCte = forbidRecursiveCte;
    }

    public static ComplexityBudgetRule defaults() {
        return new ComplexityBudgetRule(
                DEFAULT_MAX_JOINS, DEFAULT_MAX_SUBQUERY_DEPTH, DEFAULT_MAX_CTES,
                DEFAULT_MAX_SET_OPERATIONS, true, true);
    }

    @Override
    public String id() {
        return "GUARD_COMPLEXITY_BUDGET";
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.GUARD;
    }

    @Override
    public int order() {
        return 26;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        for (StatementInfo stmt : context.info().statements()) {
            QueryComplexity c = stmt.complexity();
            if (forbidRecursiveCte && c.hasRecursiveCte()) {
                return RuleResult.block(
                        "WITH RECURSIVE CTE is forbidden by query complexity budget",
                        "Rewrite without recursion or query a pre-computed materialised view");
            }
            if (forbidCartesianJoin && c.hasCartesianJoin()) {
                return RuleResult.block(
                        "Cartesian join (CROSS JOIN, comma join, or JOIN without ON/USING) is forbidden",
                        "Specify explicit JOIN ... ON join keys between tables");
            }
            if (c.joinCount() > maxJoins) {
                return RuleResult.block(
                        "query uses " + c.joinCount() + " JOIN(s), exceeding complexity budget of " + maxJoins,
                        "Simplify the query or query a denormalised reporting view");
            }
            if (c.maxSubqueryDepth() > maxSubqueryDepth) {
                return RuleResult.block(
                        "subquery nesting depth " + c.maxSubqueryDepth()
                                + " exceeds complexity budget of " + maxSubqueryDepth,
                        "Flatten nested subqueries into direct joins or shallow CTEs");
            }
            if (c.cteCount() > maxCtes) {
                return RuleResult.block(
                        "query defines " + c.cteCount() + " CTE(s), exceeding complexity budget of " + maxCtes,
                        "Reduce the number of WITH CTEs to at most " + maxCtes);
            }
            if (c.setOperationCount() > maxSetOperations) {
                return RuleResult.block(
                        "query uses " + c.setOperationCount()
                                + " set operation(s) (UNION/INTERSECT/EXCEPT), exceeding budget of " + maxSetOperations,
                        "Reduce chained UNION/INTERSECT/EXCEPT branches to at most " + maxSetOperations);
            }
        }
        return RuleResult.pass();
    }
}
