package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;

/**
 * Advisory ({@link Severity#INFO}) noting deduplicating {@code UNION} (without {@code ALL}), which
 * forces PostgreSQL to execute a full {@code Unique} / {@code HashAggregate} across all branches.
 *
 * @since 0.6.0
 */
public final class UnionVsUnionAllRule implements SqlRule {

    public static final String RULE_ID = "OPT_UNION_VS_UNION_ALL";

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
        return 275;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        for (StatementInfo stmt : context.info().statements()) {
            if (stmt.hasOptimizerFlag(StatementInfo.FLAG_UNION_DISTINCT)) {
                int count = Math.max(1, stmt.complexity().unionDistinctCount());
                return RuleResult.report(
                        Severity.INFO,
                        "Statement uses " + count
                                + " deduplicating UNION operator(s), forcing a full Unique / HashAggregate pass",
                        "Use UNION ALL if branches are disjoint or duplicates are acceptable");
            }
        }
        return RuleResult.pass();
    }
}
