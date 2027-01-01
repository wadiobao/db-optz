package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;

/**
 * Advises replacing scalar {@code (SELECT COUNT(*) FROM ...) > 0} / {@code = 0} existence checks
 * with {@code [NOT] EXISTS (SELECT 1 FROM ...)} so PostgreSQL short-circuits on the very first
 * matching row via a Semi/Anti Join.
 *
 * @since 0.6.0
 */
public final class CountForExistenceRule implements SqlRule {

    public static final String RULE_ID = "OPT_COUNT_FOR_EXISTENCE";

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
        return 265;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        for (StatementInfo stmt : context.info().statements()) {
            if (stmt.hasOptimizerFlag(StatementInfo.FLAG_COUNT_EXISTENCE_CHECK)) {
                return RuleResult.report(
                        Severity.WARN,
                        "Scalar COUNT(*) compared against 0 scans all matching rows just to check existence",
                        "Replace with EXISTS (SELECT 1 FROM ...) / NOT EXISTS (SELECT 1 FROM ...) to short-circuit on the first match");
            }
        }
        return RuleResult.pass();
    }
}
