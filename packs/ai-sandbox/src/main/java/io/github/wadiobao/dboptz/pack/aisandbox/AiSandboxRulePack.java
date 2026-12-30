package io.github.wadiobao.dboptz.pack.aisandbox;

import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.pack.RulePack;
import java.util.List;
import java.util.Set;

/**
 * {@link RulePack} provider for AI / Text-to-SQL Sandbox protection
 * ({@code db-optz.packs.ai-sandbox.*}).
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
        long maxOffset = config.getLong("max-offset", AiSandboxGuardRule.DEFAULT_MAX_OFFSET);
        boolean requireLimit = config.getBoolean("require-limit", true);
        boolean allowParamLimit = config.getBoolean("allow-parameterized-limit", false);
        boolean forbidSystemCatalogs = config.getBoolean("forbid-system-catalogs", true);
        boolean forbidAmplifying = config.getBoolean("forbid-amplifying-functions", true);
        boolean forbidPii = config.getBoolean("forbid-pii-columns", true);
        List<String> allowedTables = config.getStringList("allowed-tables");
        List<String> deniedTables = config.getStringList("denied-tables");
        List<String> deniedColumns = config.containsKey("denied-columns")
                ? config.getStringList("denied-columns")
                : List.copyOf(AiSandboxGuardRule.DEFAULT_DENIED_COLUMNS);

        int maxJoins = config.getInt("max-joins", ComplexityBudgetRule.DEFAULT_MAX_JOINS);
        int maxSubqueryDepth = config.getInt("max-subquery-depth", ComplexityBudgetRule.DEFAULT_MAX_SUBQUERY_DEPTH);
        int maxCtes = config.getInt("max-ctes", ComplexityBudgetRule.DEFAULT_MAX_CTES);
        int maxSetOperations = config.getInt("max-set-operations", ComplexityBudgetRule.DEFAULT_MAX_SET_OPERATIONS);
        boolean forbidCartesian = config.getBoolean("forbid-cartesian-join", true);
        boolean forbidRecursiveCte = config.getBoolean("forbid-recursive-cte", true);

        return List.of(
                new AiSandboxGuardRule(
                        maxRows, maxOffset, requireLimit, allowParamLimit,
                        forbidSystemCatalogs, forbidAmplifying, forbidPii,
                        allowedTables, deniedTables, deniedColumns),
                new ComplexityBudgetRule(
                        maxJoins, maxSubqueryDepth, maxCtes, maxSetOperations,
                        forbidCartesian, forbidRecursiveCte));
    }

    @Override
    public Set<String> knownRuleIds() {
        return Set.of("GUARD_AI_SANDBOX", "GUARD_COMPLEXITY_BUDGET");
    }
}
