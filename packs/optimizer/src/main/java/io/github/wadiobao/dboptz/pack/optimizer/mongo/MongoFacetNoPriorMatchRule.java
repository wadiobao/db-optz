package io.github.wadiobao.dboptz.pack.optimizer.mongo;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.MongoRuleContext;

/**
 * Advises placing an indexed {@code $match} (or {@code $geoNear}/{@code $search}) before
 * {@code $facet}: sub-pipelines inside {@code $facet} cannot use collection indexes, so an
 * unfiltered {@code $facet} feeds the entire collection into every facet branch and risks hitting
 * the 16 MB BSON document output limit.
 *
 * @since 0.6.0
 */
public final class MongoFacetNoPriorMatchRule implements MongoRule {

    public static final String RULE_ID = "MONGO_OPT_FACET_NO_PRIOR_MATCH";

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
        return 225;
    }

    @Override
    public RuleResult evaluate(MongoRuleContext context) {
        MongoOperationInfo op = context.operation();
        if (!op.parsed()
                || !op.hasOptimizerFlag(MongoOperationInfo.FLAG_FACET_NO_PRIOR_MATCH)) {
            return RuleResult.pass();
        }
        return RuleResult.report(
                Severity.WARN,
                "$facet appears without a preceding $match / $geoNear / $search stage — sub-pipelines "
                        + "inside $facet cannot use indexes and will process the full collection",
                "Add a selective indexed $match stage immediately before $facet");
    }
}
