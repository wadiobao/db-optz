package io.github.wadiobao.dboptz.pack.fintech;

import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.pack.RulePack;
import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import io.github.wadiobao.dboptz.pack.fintech.rule.LedgerAppendOnlyRule;
import io.github.wadiobao.dboptz.pack.fintech.rule.PiiColumnAccessRule;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * {@link RulePack} provider for Fintech &amp; Banking SQL guards ({@code sql-optz.packs.fintech.*}).
 *
 * @since 0.4.0
 */
public final class FintechRulePack implements RulePack {

    public static final String PACK_ID = "fintech";

    @Override
    public String id() {
        return PACK_ID;
    }

    @Override
    public String displayName() {
        return "Fintech & Banking Guard Pack";
    }

    @Override
    public List<SqlRule> createRules(RulePackConfig config) {
        if (config.containsKey("enabled") && !config.getBoolean("enabled", true)) {
            return List.of();
        }
        List<SqlRule> rules = new ArrayList<>();
        List<String> ledgerTables = config.getStringList("ledger-tables");
        boolean schemaTagLedger = config.getBoolean("use-schema-tags", false);
        if (!ledgerTables.isEmpty() || schemaTagLedger) {
            rules.add(new LedgerAppendOnlyRule(ledgerTables, true));
        }

        boolean piiEnabled = config.getBoolean("pii-enabled", false);
        List<String> piiCols = config.getStringList("pii-columns");
        boolean piiBlocking = config.getBoolean("pii-blocking", false);
        if (piiEnabled || !piiCols.isEmpty() || piiBlocking) {
            var patterns = piiCols.isEmpty() ? PiiColumnAccessRule.DEFAULT_PII_PATTERNS : piiCols;
            rules.add(piiBlocking
                    ? PiiColumnAccessRule.strict(patterns)
                    : PiiColumnAccessRule.advisory(patterns));
        }
        return List.copyOf(rules);
    }

    @Override
    public Set<String> knownRuleIds() {
        return Set.of(
                "GUARD_LEDGER_APPEND_ONLY",
                "GUARD_PII_COLUMN_ACCESS",
                "LINT_PII_COLUMN_ACCESS");
    }
}
