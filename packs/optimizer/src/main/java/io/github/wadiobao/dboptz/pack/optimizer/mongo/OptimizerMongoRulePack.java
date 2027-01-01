package io.github.wadiobao.dboptz.pack.optimizer.mongo;

import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.pack.MongoRulePack;
import java.util.List;
import java.util.Set;

/**
 * {@link MongoRulePack} provider contributing the 6 deep MongoDB 5–8 aggregation and projection
 * optimization advisory rules ({@code db-optz.packs.optimizer.*}).
 *
 * <p>Opt-in via {@code db-optz.packs.optimizer.enabled=true} so adding the JAR never introduces
 * unexpected advisory noise until explicitly activated.
 *
 * @since 0.6.0
 */
public final class OptimizerMongoRulePack implements MongoRulePack {

    public static final String PACK_ID = "optimizer";

    @Override
    public String id() {
        return PACK_ID;
    }

    @Override
    public String displayName() {
        return "Query Optimizer Suite Pack (MongoDB)";
    }

    @Override
    public List<MongoRule> createRules(MongoConfig mongoConfig, RulePackConfig packConfig) {
        if (packConfig == null || packConfig.isEmpty() || !packConfig.getBoolean("enabled", true)) {
            return List.of();
        }
        return List.of(
                new MongoUnindexedLookupRule(),
                new MongoStageOrderRule(),
                new MongoPipelineLookupNoMatchRule(),
                new MongoFacetNoPriorMatchRule(),
                new MongoMissingProjectionRule(),
                new MongoLateProjectRule());
    }

    @Override
    public Set<String> knownRuleIds() {
        return Set.of(
                MongoUnindexedLookupRule.RULE_ID,
                MongoStageOrderRule.RULE_ID,
                MongoPipelineLookupNoMatchRule.RULE_ID,
                MongoFacetNoPriorMatchRule.RULE_ID,
                MongoMissingProjectionRule.RULE_ID,
                MongoLateProjectRule.RULE_ID);
    }
}
