package io.github.wadiobao.dboptz.pack.fintech;

import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import io.github.wadiobao.dboptz.pack.fintech.rule.BalanceAtomicUpdateRule;
import io.github.wadiobao.dboptz.pack.fintech.rule.LedgerAppendOnlyRule;
import io.github.wadiobao.dboptz.pack.fintech.rule.PiiBulkExportGuardRule;
import io.github.wadiobao.dboptz.pack.fintech.rule.PiiColumnAccessRule;
import io.github.wadiobao.dboptz.pack.fintech.rule.PiiReadAuditRule;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.pack.RulePack;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * {@link RulePack} provider for Fintech &amp; Banking SQL guards ({@code db-optz.packs.fintech.*}).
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
        boolean schemaTags = config.getBoolean("use-schema-tags", false);
        if (!ledgerTables.isEmpty() || schemaTags) {
            rules.add(new LedgerAppendOnlyRule(ledgerTables, true));
        }

        List<String> balanceColumns = config.getStringList("balance-columns");
        if (!balanceColumns.isEmpty() || schemaTags) {
            List<String> lockCols = config.getStringList("optimistic-lock-columns");
            rules.add(new BalanceAtomicUpdateRule(balanceColumns, lockCols, true));
        }

        boolean piiEnabled = config.getBoolean("pii-enabled", false);
        List<String> piiCols = config.getStringList("pii-columns");
        boolean piiBlocking = config.getBoolean("pii-blocking", false);
        boolean ignoreCountNull = config.getBoolean("pii-ignore-count-and-null-checks", false);
        Collection<String> patterns = piiCols.isEmpty() ? PiiColumnAccessRule.DEFAULT_PII_PATTERNS : piiCols;
        if (piiEnabled || !piiCols.isEmpty() || piiBlocking) {
            rules.add(piiBlocking
                    ? PiiColumnAccessRule.strict(patterns, ignoreCountNull)
                    : PiiColumnAccessRule.advisory(patterns, ignoreCountNull));
        }

        if (config.containsKey("pii-max-export-rows")) {
            long maxExportRows = config.getLong("pii-max-export-rows", PiiBulkExportGuardRule.DEFAULT_MAX_EXPORT_ROWS);
            if (maxExportRows > 0) {
                rules.add(new PiiBulkExportGuardRule(patterns, maxExportRows));
            }
        }

        if (config.getBoolean("pii-audit-reads", false)) {
            rules.add(new PiiReadAuditRule(patterns));
        }

        return List.copyOf(rules);
    }

    @Override
    public Set<String> knownRuleIds() {
        return Set.of(
                "GUARD_LEDGER_APPEND_ONLY",
                "GUARD_BALANCE_ATOMIC_UPDATE",
                "GUARD_PII_COLUMN_ACCESS",
                "LINT_PII_COLUMN_ACCESS",
                "GUARD_PII_BULK_EXPORT",
                "AUDIT_PII_READ");
    }
}
