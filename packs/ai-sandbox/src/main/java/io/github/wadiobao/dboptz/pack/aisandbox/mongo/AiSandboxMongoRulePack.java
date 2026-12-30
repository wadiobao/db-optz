package io.github.wadiobao.dboptz.pack.aisandbox.mongo;

import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.pack.MongoRulePack;
import java.util.List;
import java.util.Set;

/**
 * {@link MongoRulePack} provider contributing the fail-closed AI / Text-to-MQL sandbox guard for
 * MongoDB ({@code db-optz.mongo.ai-sandbox.*}).
 *
 * @since 0.5.0
 */
public final class AiSandboxMongoRulePack implements MongoRulePack {

    public static final String PACK_ID = "ai-sandbox";

    @Override
    public String id() {
        return PACK_ID;
    }

    @Override
    public String displayName() {
        return "AI / Text-to-MQL Sandbox Pack (MongoDB)";
    }

    @Override
    public List<MongoRule> createRules(MongoConfig mongoConfig, RulePackConfig packConfig) {
        if (mongoConfig == null || !mongoConfig.aiSandbox().enabled()) {
            return List.of();
        }
        return List.of(new MongoAiSandboxRule(mongoConfig.aiSandbox()));
    }

    @Override
    public Set<String> knownRuleIds() {
        return Set.of(MongoAiSandboxRule.RULE_ID);
    }
}
