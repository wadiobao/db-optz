package io.github.wadiobao.dboptz.mongo.rule;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationKind;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.MongoRuleContext;

/**
 * Fail-closed guard blocking destructive MongoDB writes ({@code deleteMany}, {@code updateMany},
 * {@code drop}, bulk empty writes, and raw write {@code runCommand}) that use an empty or
 * tautological filter.
 *
 * @since 0.5.0
 */
public final class MongoEmptyFilterWriteRule implements MongoRule {

    public static final String RULE_ID = "MONGO_GUARD_EMPTY_FILTER_WRITE";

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
        return 10;
    }

    @Override
    public RuleResult evaluate(MongoRuleContext context) {
        MongoOperationInfo op = context.operation();
        MongoOperationKind kind = op.kind();
        if (kind == MongoOperationKind.DROP_COLLECTION || kind == MongoOperationKind.DROP_DATABASE) {
            return RuleResult.block(
                    "Destructive " + kind.name() + " blocked by " + RULE_ID
                            + (op.collection().isEmpty() ? "" : " on collection '" + op.collection() + "'"),
                    "Use an explicit migration workflow or audited @DbOptzBypass if dropping is intentional");
        }
        if (op.hasOutStage()) {
            return RuleResult.block(
                    "Destructive aggregation $out stage blocked by " + RULE_ID
                            + " (replaces entire target collection)",
                    "Use scoped updates or audited @DbOptzBypass for full-collection replacement");
        }
        if (isGuardedWrite(op) && op.effectivelyEmptyFilter()) {
            return RuleResult.block(
                    "MongoDB " + kind.name() + " with empty or tautological filter blocked on collection '"
                            + op.collection() + "'",
                    "Provide a selective filter predicate before executing multi-document writes");
        }
        return RuleResult.PASS;
    }

    private static boolean isGuardedWrite(MongoOperationInfo op) {
        return switch (op.kind()) {
            case DELETE_MANY, DELETE_ONE, UPDATE_MANY, UPDATE_ONE, REPLACE_ONE,
                    FIND_ONE_AND_DELETE, FIND_ONE_AND_UPDATE, FIND_ONE_AND_REPLACE, DDL_WRITE -> true;
            case RUN_COMMAND -> op.rawCommandWrite();
            default -> false;
        };
    }
}
