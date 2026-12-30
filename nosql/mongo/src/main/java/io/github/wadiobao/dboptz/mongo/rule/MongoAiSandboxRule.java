package io.github.wadiobao.dboptz.mongo.rule;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig.AiSandboxConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationKind;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.MongoRuleContext;
import java.util.Objects;

/**
 * Fail-closed AI / Text-to-MQL sandbox guard for MongoDB.
 *
 * <p>Permits only read-only {@code find}, {@code aggregate}, {@code countDocuments}, and
 * {@code distinct} queries (plus infrastructure heartbeats), enforces collection allowlists and
 * denylists, forbids {@code $out}/{@code $merge}/{@code $documents}/admin stages and execution-level
 * {@code explain} commands, bounds {@code limit}, {@code skip}, pipeline stages, and {@code $lookup}
 * count, and blocks projection of denied sensitive fields.
 *
 * @since 0.5.0
 */
public final class MongoAiSandboxRule implements MongoRule {

    public static final String RULE_ID = "MONGO_GUARD_AI_SANDBOX";

    private final AiSandboxConfig config;

    public MongoAiSandboxRule(AiSandboxConfig config) {
        this.config = Objects.requireNonNull(config, "config");
    }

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
        return 12;
    }

    @Override
    public RuleResult evaluate(MongoRuleContext context) {
        MongoOperationInfo op = context.operation();
        if (op.kind() == MongoOperationKind.RUN_COMMAND) {
            if (op.rawCommandInfraSafe()) {
                return RuleResult.PASS;
            }
            if (op.rawCommandExecutionExplain()) {
                return RuleResult.block(
                        "AI sandbox blocked execution-level explain command (DoS risk)",
                        "Use QUERY_PLANNER verbosity only");
            }
            return RuleResult.block(
                    "AI sandbox blocked raw runCommand('" + op.rawCommandName() + "')",
                    "Use standard read-only find/aggregate queries against allowlisted collections");
        }

        if (op.isEffectiveWrite() || !isAllowedReadKind(op.kind())) {
            return RuleResult.block(
                    "AI sandbox permits only read-only find/aggregate/count/distinct; blocked " + op.kind().name(),
                    "Remove write operations and $out/$merge stages");
        }

        if (op.hasAdminPipelineStage()) {
            return RuleResult.block(
                    "AI sandbox blocked system/admin aggregation stage ($currentOp/$collStats/$indexStats/...)",
                    "Query application collections only");
        }

        if (op.hasDocumentsStage()) {
            return RuleResult.block(
                    "AI sandbox blocked $documents fabrication stage",
                    "Query allowlisted collections directly");
        }

        // Collection allowlist / denylist check across primary + $lookup/$unionWith targets.
        if (op.referencedCollections().isEmpty() && !config.allowedCollections().isEmpty()) {
            return RuleResult.block(
                    "AI sandbox blocked collection-less operation",
                    "Target an explicitly allowlisted collection");
        }
        for (String coll : op.referencedCollections()) {
            if (isSystemCollection(coll) || GlobMatcher.matchesAny(coll, config.deniedCollections())) {
                return RuleResult.block(
                        "AI sandbox blocked access to denied/system collection '" + coll + "'",
                        "Query only approved non-sensitive collections");
            }
            if (!config.allowedCollections().isEmpty()
                    && !GlobMatcher.matchesAny(coll, config.allowedCollections())) {
                return RuleResult.block(
                        "AI sandbox blocked access to non-allowlisted collection '" + coll + "'",
                        "Add '" + coll + "' to db-optz.mongo.ai-sandbox.allowed-collections if permitted");
            }
        }

        // Limit & Skip bounds on FIND and AGGREGATE.
        if (op.kind() == MongoOperationKind.FIND || op.kind() == MongoOperationKind.AGGREGATE) {
            if (op.limit() == null || op.limit() <= 0) {
                return RuleResult.block(
                        "AI sandbox requires an explicit limit <= " + config.maxRows()
                                + " on " + op.kind().name() + "('" + op.collection() + "')",
                        "Add .limit(" + config.maxRows() + ") or a $limit stage");
            }
            if (op.limit() > config.maxRows()) {
                return RuleResult.block(
                        "AI sandbox limit " + op.limit() + " exceeds maxRows=" + config.maxRows(),
                        "Reduce limit to <= " + config.maxRows());
            }
            if (op.skip() != null && op.skip() > config.maxSkip()) {
                return RuleResult.block(
                        "AI sandbox skip " + op.skip() + " exceeds maxSkip=" + config.maxSkip(),
                        "Use keyset pagination instead of large skip offsets");
            }
        }

        if (op.kind() == MongoOperationKind.AGGREGATE) {
            if (op.pipelineStageCount() > config.maxPipelineStages()) {
                return RuleResult.block(
                        "AI sandbox aggregation has " + op.pipelineStageCount()
                                + " stages (max=" + config.maxPipelineStages() + ")",
                        "Simplify the aggregation pipeline");
            }
            if (op.lookupStageCount() > config.maxLookupStages()) {
                return RuleResult.block(
                        "AI sandbox aggregation has " + op.lookupStageCount()
                                + " $lookup/$graphLookup stages (max=" + config.maxLookupStages() + ")",
                        "Reduce cross-collection lookups");
            }
        }

        // Denied fields projection check.
        if (!config.deniedFields().isEmpty()) {
            for (String projected : op.projectedFields()) {
                if (GlobMatcher.matchesAny(projected, config.deniedFields())) {
                    return RuleResult.block(
                            "AI sandbox blocked projection of sensitive field '" + projected + "'",
                            "Remove sensitive fields from projection/$project");
                }
            }
        }

        return RuleResult.PASS;
    }

    private static boolean isAllowedReadKind(MongoOperationKind kind) {
        return kind == MongoOperationKind.FIND
                || kind == MongoOperationKind.AGGREGATE
                || kind == MongoOperationKind.COUNT
                || kind == MongoOperationKind.DISTINCT;
    }

    private static boolean isSystemCollection(String coll) {
        return coll != null && (coll.startsWith("system.") || "fs.chunks".equals(coll));
    }
}
