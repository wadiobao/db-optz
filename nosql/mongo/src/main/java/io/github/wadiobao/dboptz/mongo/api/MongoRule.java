package io.github.wadiobao.dboptz.mongo.api;

import io.github.wadiobao.dboptz.kernel.api.OptzRule;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;

/**
 * Pluggable MongoDB rule evaluated by {@code MongoRuleEngine} against a literal-free
 * {@link MongoOperationInfo}.
 *
 * @since 0.5.0
 */
public interface MongoRule extends OptzRule {

    /**
     * Evaluates this rule against the analyzed MongoDB operation.
     *
     * @param context immutable evaluation context
     * @return {@link RuleResult#PASS} or a violation/advisory result
     */
    RuleResult evaluate(MongoRuleContext context);
}
