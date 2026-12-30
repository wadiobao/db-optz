package io.github.wadiobao.dboptz.mongo.engine;

import io.github.wadiobao.dboptz.kernel.api.OptzRule;
import io.github.wadiobao.dboptz.kernel.api.OptzRuleContributor;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoGuardViolationException;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.explain.MongoAsyncExplainAnalyzer;
import io.github.wadiobao.dboptz.mongo.rule.MongoAiSandboxRule;
import io.github.wadiobao.dboptz.mongo.rule.MongoEmptyFilterWriteRule;
import io.github.wadiobao.dboptz.mongo.rule.MongoLargeSkipRule;
import io.github.wadiobao.dboptz.mongo.rule.MongoNoServerJsRule;
import io.github.wadiobao.dboptz.mongo.rule.MongoReadOnlyGuardRule;
import io.github.wadiobao.dboptz.mongo.rule.MongoTenantInsertRequiredRule;
import io.github.wadiobao.dboptz.mongo.rule.MongoTenantIsolationRule;
import io.github.wadiobao.dboptz.mongo.rule.MongoUnanchoredRegexRule;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Deterministic registry of active {@link MongoRule} instances implementing
 * {@link OptzRuleContributor} so shared configuration validation and {@code /actuator/dboptz}
 * recognize all 11 built-in MongoDB rule IDs (including N+1 and async EXPLAIN rules).
 *
 * @since 0.5.0
 */
public final class MongoRuleRegistry implements OptzRuleContributor {

    /** All 11 built-in MongoDB rule IDs recognized across guard, lint, N+1, and async explain. */
    public static final Set<String> BUILTIN_RULE_IDS = Set.of(
            MongoEmptyFilterWriteRule.RULE_ID,
            MongoNoServerJsRule.RULE_ID,
            MongoTenantIsolationRule.RULE_ID,
            MongoTenantInsertRequiredRule.RULE_ID,
            MongoReadOnlyGuardRule.RULE_ID,
            MongoAiSandboxRule.RULE_ID,
            MongoUnanchoredRegexRule.RULE_ID,
            MongoLargeSkipRule.RULE_ID,
            MongoOperationTracker.RULE_ID,
            MongoAsyncExplainAnalyzer.RULE_COLLSCAN,
            MongoAsyncExplainAnalyzer.RULE_IN_MEMORY_SORT);

    private final List<MongoRule> orderedRules;
    private final Set<String> knownIds;

    public MongoRuleRegistry(List<? extends MongoRule> rules) {
        Objects.requireNonNull(rules, "rules");
        Map<String, MongoRule> byId = new LinkedHashMap<>();
        for (MongoRule rule : rules) {
            Objects.requireNonNull(rule, "rule");
            byId.put(rule.id().toUpperCase(Locale.ROOT), rule);
        }
        List<MongoRule> sorted = new ArrayList<>(byId.values());
        sorted.sort(Comparator.comparingInt(OptzRule::order).thenComparing(OptzRule::id));
        this.orderedRules = List.copyOf(sorted);

        Set<String> ids = new TreeSet<>(BUILTIN_RULE_IDS);
        ids.addAll(byId.keySet());
        this.knownIds = Set.copyOf(ids);
    }

    /** Creates a default registry populated from {@link MongoConfig} plus optional custom rules. */
    public static MongoRuleRegistry fromConfig(
            MongoConfig config,
            boolean forceReadOnlyRule,
            List<? extends MongoRule> customRules) {
        MongoConfig cfg = config == null ? MongoConfig.defaults() : config;
        List<MongoRule> rules = new ArrayList<>();
        rules.add(new MongoEmptyFilterWriteRule());
        rules.add(new MongoNoServerJsRule());
        if (cfg.readOnly() || forceReadOnlyRule) {
            rules.add(new MongoReadOnlyGuardRule());
        }
        if (cfg.tenant().enabled()) {
            MongoTenantIsolationRule isolation = new MongoTenantIsolationRule(cfg.tenant());
            rules.add(isolation);
            if (cfg.tenant().requireInsertField()) {
                rules.add(new MongoTenantInsertRequiredRule(isolation));
            }
        }
        if (cfg.aiSandbox().enabled()) {
            rules.add(new MongoAiSandboxRule(cfg.aiSandbox()));
        }
        rules.add(new MongoUnanchoredRegexRule());
        rules.add(new MongoLargeSkipRule(cfg.largeSkipThreshold()));
        if (customRules != null) {
            rules.addAll(customRules);
        }
        return new MongoRuleRegistry(rules);
    }

    /** Returns the deterministically ordered list of active {@link MongoRule} instances. */
    public List<MongoRule> mongoRules() {
        return orderedRules;
    }

    @Override
    public String engine() {
        return MongoGuardViolationException.ENGINE;
    }

    @Override
    public List<OptzRule> rules() {
        return List.copyOf(orderedRules);
    }

    @Override
    public Set<String> knownRuleIds() {
        return knownIds;
    }
}
