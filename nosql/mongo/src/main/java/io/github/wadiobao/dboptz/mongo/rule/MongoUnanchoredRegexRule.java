package io.github.wadiobao.dboptz.mongo.rule;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.MongoRuleContext;

/**
 * Advisory linter warning when a MongoDB {@code $regex} predicate cannot efficiently use a B-Tree
 * index (missing leading {@code ^}, leading wildcard {@code ^.*}, multiline {@code m} flag, or
 * case-insensitive {@code i} option without matching {@code Collation}).
 *
 * @since 0.5.0
 */
public final class MongoUnanchoredRegexRule implements MongoRule {

    public static final String RULE_ID = "MONGO_LINT_UNANCHORED_REGEX";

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
        return 110;
    }

    @Override
    public RuleResult evaluate(MongoRuleContext context) {
        MongoOperationInfo op = context.operation();
        if (op.unanchoredRegexDetected()) {
            String reason = op.unanchoredRegexReason() != null
                    ? op.unanchoredRegexReason()
                    : "unanchored $regex prevents B-Tree index prefix scan";
            return RuleResult.report(
                    Severity.WARN,
                    "Index-unfriendly $regex on MongoDB collection '" + op.collection() + "': " + reason,
                    "Anchor regex with '^' (case-sensitive), use a matching case-insensitive Collation index, or use Atlas Search / $text");
        }
        return RuleResult.PASS;
    }
}
