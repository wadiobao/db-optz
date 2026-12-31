package io.github.wadiobao.dboptz.pack.optimizer.mongo;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.MongoRuleContext;

/**
 * Advisory ({@link Severity#INFO}) noting aggregation pipelines that place {@code $project} only
 * after {@code $lookup}, carrying unneeded document fields through join buffers.
 *
 * @since 0.6.0
 */
public final class MongoLateProjectRule implements MongoRule {

    public static final String RULE_ID = "MONGO_OPT_LATE_PROJECT";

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
    public RuleResult evaluate(MongoRuleContext context) {
        MongoOperationInfo op = context.operation();
        if (!op.parsed()
                || !op.hasOptimizerFlag(MongoOperationInfo.FLAG_LATE_PROJECT_AFTER_LOOKUP)) {
            return RuleResult.pass();
        }
        return RuleResult.report(
                Severity.INFO,
                "Aggregation pipeline applies $project only after $lookup, carrying full outer documents through join buffers",
                "Add an early $project stage before $lookup retaining only the join key and needed fields");
    }
}
