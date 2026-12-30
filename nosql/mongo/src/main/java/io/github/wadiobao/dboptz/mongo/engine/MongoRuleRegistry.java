package io.github.wadiobao.dboptz.mongo.engine;

import io.github.wadiobao.dboptz.kernel.api.OptzRule;
import io.github.wadiobao.dboptz.kernel.api.OptzRuleContributor;
import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoGuardViolationException;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.pack.MongoRulePack;
import io.github.wadiobao.dboptz.mongo.api.pack.MongoRulePackLoader;
import io.github.wadiobao.dboptz.mongo.explain.MongoAsyncExplainAnalyzer;
import io.github.wadiobao.dboptz.mongo.rule.MongoEmptyFilterWriteRule;
import io.github.wadiobao.dboptz.mongo.rule.MongoLargeSkipRule;
import io.github.wadiobao.dboptz.mongo.rule.MongoNoServerJsRule;
import io.github.wadiobao.dboptz.mongo.rule.MongoReadOnlyGuardRule;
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
 * recognize all built-in core MongoDB rules plus any discovered {@link MongoRulePack} plugins
 * (such as {@code db-optz-pack-saas} and {@code db-optz-pack-ai-sandbox}).
 *
 * @since 0.5.0
 */
public final class MongoRuleRegistry implements OptzRuleContributor {

    /** All 8 built-in core MongoDB rule IDs (guards, lints, N+1, and async EXPLAIN). */
    public static final Set<String> BUILTIN_RULE_IDS = Set.of(
            MongoEmptyFilterWriteRule.RULE_ID,
            MongoNoServerJsRule.RULE_ID,
            MongoReadOnlyGuardRule.RULE_ID,
            MongoUnanchoredRegexRule.RULE_ID,
            MongoLargeSkipRule.RULE_ID,
            MongoOperationTracker.RULE_ID,
            MongoAsyncExplainAnalyzer.RULE_COLLSCAN,
            MongoAsyncExplainAnalyzer.RULE_IN_MEMORY_SORT);

    private final List<MongoRule> orderedRules;
    private final Set<String> knownIds;

    public MongoRuleRegistry(List<? extends MongoRule> rules) {
        this(rules, Set.of());
    }

    public MongoRuleRegistry(List<? extends MongoRule> rules, Set<String> extraKnownRuleIds) {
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
        if (extraKnownRuleIds != null) {
            for (String id : extraKnownRuleIds) {
                if (id != null && !id.isBlank()) {
                    ids.add(id.trim().toUpperCase(Locale.ROOT));
                }
            }
        }
        this.knownIds = Set.copyOf(ids);
    }

    /**
     * Creates a registry populated with core MongoDB rules, any {@link MongoRulePack} plugins
     * discovered on the classpath via {@link java.util.ServiceLoader}, and optional custom rules.
     */
    public static MongoRuleRegistry fromConfig(
            MongoConfig config,
            boolean forceReadOnlyRule,
            List<? extends MongoRule> customRules) {
        return fromConfig(config, forceReadOnlyRule, MongoRulePackLoader.discover(), Map.of(), customRules);
    }

    /**
     * Creates a registry populated with core MongoDB rules, explicit {@link MongoRulePack} plugins
     * (with per-pack {@link RulePackConfig}), and optional custom rules.
     */
    public static MongoRuleRegistry fromConfig(
            MongoConfig config,
            boolean forceReadOnlyRule,
            List<? extends MongoRulePack> packs,
            Map<String, RulePackConfig> packConfigs,
            List<? extends MongoRule> customRules) {
        MongoConfig cfg = config == null ? MongoConfig.defaults() : config;
        List<MongoRule> rules = new ArrayList<>();
        rules.add(new MongoEmptyFilterWriteRule());
        rules.add(new MongoNoServerJsRule());
        if (cfg.readOnly() || forceReadOnlyRule) {
            rules.add(new MongoReadOnlyGuardRule());
        }
        rules.add(new MongoUnanchoredRegexRule());
        rules.add(new MongoLargeSkipRule(cfg.largeSkipThreshold()));

        Set<String> extraKnownIds = new TreeSet<>();
        if (packs != null) {
            for (MongoRulePack pack : packs) {
                if (pack == null) {
                    continue;
                }
                if (pack.knownRuleIds() != null) {
                    extraKnownIds.addAll(pack.knownRuleIds());
                }
                RulePackConfig packCfg = packConfigs == null
                        ? RulePackConfig.EMPTY
                        : packConfigs.getOrDefault(pack.id().toLowerCase(Locale.ROOT), RulePackConfig.EMPTY);
                List<MongoRule> packRules = pack.createRules(cfg, packCfg);
                if (packRules != null) {
                    rules.addAll(packRules);
                }
            }
        }
        if (customRules != null) {
            rules.addAll(customRules);
        }
        return new MongoRuleRegistry(rules, extraKnownIds);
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
