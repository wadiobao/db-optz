package io.github.wadiobao.dboptz.mongo.rule;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationKind;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.MongoRuleContext;

/**
 * Fail-closed guard blocking all MongoDB data/schema mutations (including {@code $out}/{@code $merge}
 * aggregation stages and mutating {@code runCommand} payloads) while permitting read queries and
 * driver infrastructure commands ({@code ping}, {@code hello}, {@code buildInfo}, etc.).
 *
 * @since 0.5.0
 */
public final class MongoReadOnlyGuardRule implements MongoRule {

    public static final String RULE_ID = "MONGO_GUARD_READ_ONLY";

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
        return 5;
    }

    @Override
    public RuleResult evaluate(MongoRuleContext context) {
        MongoOperationInfo op = context.operation();
        if (op.kind() == MongoOperationKind.RUN_COMMAND && op.rawCommandInfraSafe()) {
            return RuleResult.PASS;
        }
        if (op.isEffectiveWrite()) {
            String detail = op.hasWritePipelineStage()
                    ? "aggregation pipeline contains write stage ($out/$merge)"
                    : op.kind() == MongoOperationKind.RUN_COMMAND
                            ? "mutating/non-read-only runCommand('" + op.rawCommandName() + "')"
                            : "write operation " + op.kind().name();
            return RuleResult.block(
                    "Read-only guard blocked MongoDB " + detail
                            + (op.collection().isEmpty() ? "" : " on collection '" + op.collection() + "'"),
                    "Route mutations to a read-write client or disable MONGO_GUARD_READ_ONLY");
        }
        return RuleResult.PASS;
    }
}
