package io.github.wadiobao.dboptz.pack.saas.mongo;

import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.pack.MongoRulePack;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * {@link MongoRulePack} provider contributing Multi-Tenant SaaS isolation &amp; runtime Anti-IDOR
 * guards for MongoDB ({@code db-optz.mongo.tenant.*}).
 *
 * @since 0.5.0
 */
public final class SaasMongoRulePack implements MongoRulePack {

    public static final String PACK_ID = "saas";

    @Override
    public String id() {
        return PACK_ID;
    }

    @Override
    public String displayName() {
        return "Multi-Tenant SaaS Isolation Pack (MongoDB)";
    }

    @Override
    public List<MongoRule> createRules(MongoConfig mongoConfig, RulePackConfig packConfig) {
        if (mongoConfig == null || !mongoConfig.tenant().enabled()) {
            return List.of();
        }
        List<MongoRule> rules = new ArrayList<>(2);
        MongoTenantIsolationRule isolation = new MongoTenantIsolationRule(mongoConfig.tenant());
        rules.add(isolation);
        if (mongoConfig.tenant().requireInsertField()) {
            rules.add(new MongoTenantInsertRequiredRule(isolation));
        }
        return List.copyOf(rules);
    }

    @Override
    public Set<String> knownRuleIds() {
        return Set.of(MongoTenantIsolationRule.RULE_ID, MongoTenantInsertRequiredRule.RULE_ID);
    }
}
