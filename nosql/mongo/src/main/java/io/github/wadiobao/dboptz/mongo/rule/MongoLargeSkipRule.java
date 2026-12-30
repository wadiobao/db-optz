package io.github.wadiobao.dboptz.mongo.rule;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.MongoRuleContext;

/**
 * Advisory linter warning when a MongoDB {@code .skip(N)} or {@code $skip} offset exceeds the
 * configured threshold, causing MongoDB to scan and discard {@code N} index/document entries.
 *
 * @since 0.5.0
 */
public final class MongoLargeSkipRule implements MongoRule {

    public static final String RULE_ID = "MONGO_LINT_LARGE_SKIP";

    private final int maxSkip;

    public MongoLargeSkipRule(int maxSkip) {
        if (maxSkip < 0) {
            throw new IllegalArgumentException("maxSkip must be >= 0");
        }
        this.maxSkip = maxSkip;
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
        return 120;
    }

    @Override
    public RuleResult evaluate(MongoRuleContext context) {
        MongoOperationInfo op = context.operation();
        if (op.skip() != null && op.skip() > maxSkip) {
            return RuleResult.report(
                    Severity.WARN,
                    "Large skip offset (" + op.skip() + " > " + maxSkip + ") on MongoDB collection '"
                            + op.collection() + "'",
                    "Use keyset pagination (e.g. {_id: {$gt: lastSeenId}}) instead of large skip offsets");
        }
        return RuleResult.PASS;
    }
}
