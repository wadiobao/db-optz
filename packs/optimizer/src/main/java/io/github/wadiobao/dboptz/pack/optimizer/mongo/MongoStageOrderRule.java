package io.github.wadiobao.dboptz.pack.optimizer.mongo;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.MongoRuleContext;

/**
 * Advises moving a {@code $match} stage targeting root document fields ahead of
 * {@code $lookup} / {@code $unwind} / {@code $group} so MongoDB can apply index scans and prune
 * documents before expensive join/unwind fan-out.
 *
 * <p>Never flags {@code $sort -> $match} or {@code $project -> $match}, which MongoDB 5–8's
 * aggregation optimizer hoists automatically.
 *
 * @since 0.6.0
 */
public final class MongoStageOrderRule implements MongoRule {

    public static final String RULE_ID = "MONGO_OPT_STAGE_ORDER";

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
        return 215;
    }

    @Override
    public RuleResult evaluate(MongoRuleContext context) {
        MongoOperationInfo op = context.operation();
        if (!op.parsed()
                || !op.hasOptimizerFlag(MongoOperationInfo.FLAG_LATE_MATCH_AFTER_LOOKUP_OR_UNWIND)) {
            return RuleResult.pass();
        }
        return RuleResult.report(
                Severity.WARN,
                "Aggregation pipeline places $match on root fields after $lookup / $unwind / $group, "
                        + "blocking early index pruning and multiplying work across intermediate stages",
                "Move root-field $match predicates to stage 0 before $lookup, $unwind, or $group");
    }
}
