package io.github.wadiobao.dboptz.mongo.rule;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.MongoRuleContext;

/**
 * Fail-closed guard blocking server-side JavaScript execution ({@code $where}, {@code $function},
 * {@code $accumulator}, {@code BsonJavaScript}, {@code mapReduce}, and {@code runCommand({eval:...})})
 * to prevent NoSQL JavaScript injection and MongoDB CPU exhaustion.
 *
 * @since 0.5.0
 */
public final class MongoNoServerJsRule implements MongoRule {

    public static final String RULE_ID = "MONGO_GUARD_NO_SERVER_JS";

    @Override
    public String id() {
        return RULE_ID;
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.GUARD;
    }

    @Override
    public int order() {
        return 15;
    }

    @Override
    public RuleResult evaluate(MongoRuleContext context) {
        MongoOperationInfo op = context.operation();
        if (op.serverJsDetected()) {
            String reason = op.serverJsReason() != null
                    ? op.serverJsReason()
                    : "server-side JavaScript execution is forbidden";
            return RuleResult.block(
                    "Blocked server-side JS in MongoDB " + op.kind().name() + ": " + reason,
                    "Replace $where/$function/$accumulator/mapReduce with native MQL or aggregation operators");
        }
        return RuleResult.PASS;
    }
}
