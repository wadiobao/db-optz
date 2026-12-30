package io.github.wadiobao.dboptz.pack.saas;

import io.github.wadiobao.dboptz.kernel.api.OptzTenantContext;
import io.github.wadiobao.dboptz.sql.api.BoundColumnValues;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementKind;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.pack.saas.TenantIsolationRule.PolicyKind;
import io.github.wadiobao.dboptz.pack.saas.TenantIsolationRule.TablePolicy;
import java.util.Objects;

/**
 * Blocks {@code INSERT} statements targeting a tenant-scoped table unless they explicitly declare
 * a target column list containing the required tenant column (for example {@code tenant_id}) and
 * do not bind it to a literal {@code NULL}.
 *
 * <p>Honors {@code failClosedOnUnknownTable} identically to {@link TenantIsolationRule}.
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
                    TablePolicy policy = isolation.resolvePolicy(table, schema);
                    if (policy.kind() == PolicyKind.UNKNOWN_FAIL_CLOSED) {
                        return RuleResult.block(
                                "INSERT target table '" + TenantIsolationRule.truncate(table)
                                        + "' metadata is unavailable under fail-closed tenant policy",
                                "Pre-warm schema metadata or declare the table explicitly under sql-optz.packs.saas");
                    }
                    if (policy.kind() != PolicyKind.TENANT_SCOPED) {
                        continue;
                    }
                    if (isolation.requireTenantContext() && !OptzTenantContext.isActive()) {
                        return RuleResult.block(
                                "missing active OptzTenantContext for INSERT into tenant-scoped table '"
                                        + TenantIsolationRule.truncate(table) + "'",
                                "Bind the authenticated tenant via OptzTenantContext.open(tenantId) before executing INSERT");
                    }
                    // Bulk COPY ... FROM STDIN streams raw rows whose tenant column values cannot be verified.
                    if (statement.kind() == StatementKind.OTHER) {
                        return RuleResult.block(
                                "bulk load into tenant-scoped table '" + TenantIsolationRule.truncate(table)
                                        + "' is forbidden because tenant column values cannot be verified",
                                "Use parameterised INSERT statements with an explicit " + policy.tenantColumn()
                                        + " column and bound non-null tenant value");
                    }
                    String requiredCol = policy.tenantColumn();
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
                    if (scope.insertNullColumns().contains(requiredCol)) {
                        return RuleResult.block(
                                "INSERT into tenant-scoped table '" + TenantIsolationRule.truncate(table)
                                        + "' binds NULL or non-bound expression to required column " + requiredCol,
                                "Bind a non-null tenant identifier to " + requiredCol);
                    }
                    if (isolation.verifyTenantContext()
                            && OptzTenantContext.isActive()
                            && !scope.insertBoundValues().isEmpty()) {
                        BoundColumnValues bound = scope.insertBoundValues().get(requiredCol);
                        RuleResult idorViolation = TenantIsolationRule.verifyBoundTenantValues(
                                table, requiredCol, bound, context.paramHints());
                        if (idorViolation != null) {
                            return idorViolation;
                        }
                    }
                }
            }
        }
        return RuleResult.pass();
    }
}
