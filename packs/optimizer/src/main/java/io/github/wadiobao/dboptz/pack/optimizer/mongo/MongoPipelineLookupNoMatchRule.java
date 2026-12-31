package io.github.wadiobao.dboptz.pack.optimizer.mongo;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.MongoRuleContext;

/**
 * Advises adding a leading {@code $match} (or {@code $geoNear}/{@code $search}) at stage 0 of a
 * pipeline-only {@code $lookup} ({@code let + pipeline} without {@code foreignField}).
 *
 * <p>Never flags MongoDB 5+ concise correlated {@code $lookup} stages that specify
 * {@code localField + foreignField + pipeline}, because MongoDB 5+ automatically pushes down the
 * equality join predicate ahead of the sub-pipeline.
 *
 * @since 0.6.0
 */
public final class MongoPipelineLookupNoMatchRule implements MongoRule {

    public static final String RULE_ID = "MONGO_OPT_PIPELINE_LOOKUP_NO_MATCH";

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
        return 220;
    }

    @Override
    public RuleResult evaluate(MongoRuleContext context) {
        MongoOperationInfo op = context.operation();
        if (!op.parsed()
                || !op.hasOptimizerFlag(MongoOperationInfo.FLAG_PIPELINE_LOOKUP_NO_MATCH)) {
            return RuleResult.pass();
        }
        return RuleResult.report(
                Severity.WARN,
                "Pipeline-only $lookup (without foreignField) lacks a leading $match at stage 0, "
                        + "scanning the full foreign collection per outer document",
                "Place an indexed $match stage at index 0 of the $lookup pipeline, or specify "
                        + "localField + foreignField for MongoDB 5+ pushdown");
    }
}
