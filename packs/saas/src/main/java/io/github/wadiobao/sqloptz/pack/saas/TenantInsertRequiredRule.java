package io.github.wadiobao.sqloptz.pack.saas;

import io.github.wadiobao.sqloptz.api.QueryScopeInfo;
import io.github.wadiobao.sqloptz.api.RuleCategory;
import io.github.wadiobao.sqloptz.api.RuleContext;
import io.github.wadiobao.sqloptz.api.RuleResult;
import io.github.wadiobao.sqloptz.api.SqlRule;
import io.github.wadiobao.sqloptz.api.StatementInfo;
import io.github.wadiobao.sqloptz.api.StatementKind;
import io.github.wadiobao.sqloptz.api.metadata.SchemaMetadata;
import java.util.Objects;

/**
 * Blocks {@code INSERT} statements targeting a tenant-scoped table unless they explicitly declare
 * a target column list containing the required tenant column (for example {@code tenant_id}).
 *
 * <p>Prevents accidental cross-tenant or null-tenant inserts caused by positional
 * {@code INSERT INTO orders VALUES (...)} statements or omitted tenant columns.
 *
 * @since 0.4.0
 */
public final class TenantInsertRequiredRule implements SqlRule {

    private final TenantIsolationRule isolation;

    public TenantInsertRequiredRule(TenantIsolationRule isolation) {
        this.isolation = Objects.requireNonNull(isolation, "isolation");
    }

    @Override
    public String id() {
        return "GUARD_TENANT_INSERT_REQUIRED";
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.GUARD;
    }

    @Override
    public int order() {
        return 36;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        for (StatementInfo statement : context.info().statements()) {
            for (QueryScopeInfo scope : statement.scopes()) {
                if (scope.kind() != StatementKind.INSERT) {
                    continue;
                }
                for (String table : scope.tables()) {
                    String requiredCol = isolation.requiredTenantColumn(table, schema);
                    if (requiredCol == null) {
                        continue;
                    }
                    if (!scope.hasExplicitInsertColumns()) {
                        return RuleResult.block(
                                "INSERT into tenant-scoped table '" + TenantIsolationRule.truncate(table)
                                        + "' must explicitly specify target columns including " + requiredCol,
                                "Rewrite as INSERT INTO " + TenantIsolationRule.truncate(table)
                                        + " (" + requiredCol + ", ...) VALUES (?, ...)");
                    }
                    if (!scope.insertTargetColumns().contains(requiredCol)) {
                        return RuleResult.block(
                                "INSERT into tenant-scoped table '" + TenantIsolationRule.truncate(table)
                                        + "' omits required column " + requiredCol,
                                "Include " + requiredCol + " in the INSERT column list and bind the active tenant");
                    }
                }
            }
        }
        return RuleResult.pass();
    }
}
