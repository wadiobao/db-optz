package io.github.wadiobao.dboptz.pack.optimizer.mongo;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationKind;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.MongoRuleContext;

/**
 * Advisory ({@link Severity#INFO}) noting multi-document {@code find()} queries that omit an
 * explicit {@code .projection(...)}, transferring full documents (including large arrays or nested
 * blobs) over the wire and preventing covered index scans.
 *
 * <p>Skips single-document lookups ({@code limit == 1}).
 *
 * @since 0.6.0
 */
public final class MongoMissingProjectionRule implements MongoRule {

    public static final String RULE_ID = "MONGO_OPT_MISSING_PROJECTION";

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
        return 230;
    }

    @Override
    public RuleResult evaluate(MongoRuleContext context) {
        MongoOperationInfo op = context.operation();
        if (!op.parsed()
                || op.kind() != MongoOperationKind.FIND
                || op.hasExplicitProjection()) {
            return RuleResult.pass();
        }
        if (op.limit() != null && op.limit() <= 1) {
            return RuleResult.pass();
        }
        String coll = MongoUnindexedLookupRule.sanitize(op.collection());
        return RuleResult.report(
                Severity.INFO,
                "Multi-document find() on '" + coll + "' omits .projection(...), transferring full BSON documents",
                "Add an explicit inclusion projection (and _id: 0 when possible) to reduce payload size and unlock covered scans");
    }
}
