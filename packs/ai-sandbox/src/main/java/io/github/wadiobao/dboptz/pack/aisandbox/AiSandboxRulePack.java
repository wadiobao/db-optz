package io.github.wadiobao.dboptz.pack.aisandbox;

import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.pack.RulePack;
import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import java.util.List;
import java.util.Set;

/**
 * {@link RulePack} provider for AI / Text-to-SQL Sandbox protection
 * ({@code sql-optz.packs.ai-sandbox.*}).
 *
 * @since 0.4.0
 */
public final class AiSandboxRulePack implements RulePack {

    public static final String PACK_ID = "ai-sandbox";

    @Override
    public String id() {
        return PACK_ID;
    }

    @Override
    public String displayName() {
        return "AI / Text-to-SQL Sandbox Pack";
    }

    @Override
    public List<SqlRule> createRules(RulePackConfig config) {
        if (config.isEmpty() || !config.getBoolean("enabled", true)) {
            return List.of();
        }
        long maxRows = config.getLong("max-rows", AiSandboxGuardRule.DEFAULT_MAX_ROWS);
        boolean requireLimit = config.getBoolean("require-limit", true);
        boolean allowParamLimit = config.getBoolean("allow-parameterized-limit", false);
        boolean forbidSystemCatalogs = config.getBoolean("forbid-system-catalogs", true);

        int maxJoins = config.getInt("max-joins", ComplexityBudgetRule.DEFAULT_MAX_JOINS);
        int maxSubqueryDepth = config.getInt("max-subquery-depth", ComplexityBudgetRule.DEFAULT_MAX_SUBQUERY_DEPTH);
        int maxCtes = config.getInt("max-ctes", ComplexityBudgetRule.DEFAULT_MAX_CTES);
        boolean forbidCartesian = config.getBoolean("forbid-cartesian-join", true);
        boolean forbidRecursiveCte = config.getBoolean("forbid-recursive-cte", true);

        return List.of(
                new AiSandboxGuardRule(maxRows, requireLimit, allowParamLimit, forbidSystemCatalogs),
                new ComplexityBudgetRule(maxJoins, maxSubqueryDepth, maxCtes, forbidCartesian, forbidRecursiveCte));
    }

    @Override
    public Set<String> knownRuleIds() {
        return Set.of("GUARD_AI_SANDBOX", "GUARD_COMPLEXITY_BUDGET");
    }
}
