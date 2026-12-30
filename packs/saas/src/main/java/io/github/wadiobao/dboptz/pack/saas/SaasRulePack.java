package io.github.wadiobao.dboptz.pack.saas;

import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.pack.RulePack;
import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * {@link RulePack} provider for Multi-Tenant SaaS isolation ({@code sql-optz.packs.saas.*}).
 *
 * @since 0.4.0
 */
public final class SaasRulePack implements RulePack {

    public static final String PACK_ID = "saas";

    @Override
    public String id() {
        return PACK_ID;
    }

    @Override
    public String displayName() {
        return "Multi-Tenant SaaS Isolation Pack";
    }

    @Override
    public List<SqlRule> createRules(RulePackConfig config) {
        if (config.isEmpty() || !config.getBoolean("enabled", true)) {
            return List.of();
        }
        String tenantCol = config.getString("tenant-column", TenantIsolationRule.DEFAULT_TENANT_COLUMN);
        List<String> tenantTables = config.getStringList("tenant-tables");
        List<String> exemptTables = config.getStringList("exempt-tables");
        boolean enforceAll = config.getBoolean("enforce-all-tables", false);
        boolean failClosedUnknown = config.getBoolean("fail-closed-on-unknown-table", false);
        boolean requireInsert = config.getBoolean("require-insert-column", true);
        boolean forbidTenantUpdate = config.getBoolean("forbid-tenant-column-update", true);
        boolean allowMultiTenantIn = config.getBoolean("allow-multi-tenant-in", true);
        boolean verifyTenantContext = config.getBoolean("verify-tenant-context", true);
        boolean requireTenantContext = config.getBoolean("require-tenant-context", false);

        TenantIsolationRule isolation = new TenantIsolationRule(
                tenantCol, tenantTables, exemptTables, enforceAll, failClosedUnknown,
                forbidTenantUpdate, allowMultiTenantIn, verifyTenantContext, requireTenantContext);
        List<SqlRule> rules = new ArrayList<>();
        rules.add(isolation);
        if (requireInsert) {
            rules.add(new TenantInsertRequiredRule(isolation));
        }
        return List.copyOf(rules);
    }

    @Override
    public Set<String> knownRuleIds() {
        return Set.of("GUARD_TENANT_ISOLATION", "GUARD_TENANT_INSERT_REQUIRED");
    }
}
