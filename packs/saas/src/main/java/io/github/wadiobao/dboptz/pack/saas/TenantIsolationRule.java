package io.github.wadiobao.dboptz.pack.saas;

import io.github.wadiobao.dboptz.kernel.api.OptzTenantContext;
import io.github.wadiobao.dboptz.sql.api.BoundColumnValues;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.ParamHints;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementKind;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.rule.guard.TableColumnAllowlistRule;
import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Enforces fail-closed multi-tenant data isolation by requiring a top-level conjunctive
 * ({@code AND}) equality predicate against a bound literal or parameter on {@code tenant_id}
 * (or a table-specific column annotated via {@code @sqloptz:tenant-scoped(col)}) for **every
 * individual lexical table occurrence** across every {@code SELECT}, {@code UPDATE}, {@code DELETE},
 * and {@code TABLE} scope—including CTEs, subqueries, self-joins, and cross-schema joins.
 *
 * <p>Also blocks destructive non-scoped statements targeting tenant tables ({@code TRUNCATE},
 * {@code MERGE}, {@code DROP}, {@code ALTER}, {@code INSERT ... ON CONFLICT DO UPDATE}).
 *
 * @since 0.4.0
 */
public final class TenantIsolationRule implements SqlRule {

    /** Semantic table tag marking a table as tenant-scoped (optionally overriding the column name). */
    public static final String TAG_TENANT_SCOPED = "tenant-scoped";

    /** Semantic table tag exempting a global/shared lookup table when enforceAllTables is enabled. */
    public static final String TAG_GLOBAL = "global";

    /** Default tenant discriminator column name. */
    public static final String DEFAULT_TENANT_COLUMN = "tenant_id";

    private static final int MAX_NAME_LENGTH = 40;

    enum PolicyKind {
        TENANT_SCOPED,
        EXEMPT,
        UNKNOWN_FAIL_CLOSED,
        UNSCOPED
    }

    record TablePolicy(PolicyKind kind, String tenantColumn) {
        static final TablePolicy EXEMPT = new TablePolicy(PolicyKind.EXEMPT, null);
        static final TablePolicy UNKNOWN_FAIL_CLOSED = new TablePolicy(PolicyKind.UNKNOWN_FAIL_CLOSED, null);
        static final TablePolicy UNSCOPED = new TablePolicy(PolicyKind.UNSCOPED, null);

        static TablePolicy scoped(String column) {
            return new TablePolicy(PolicyKind.TENANT_SCOPED, column);
        }
    }

    private final String defaultTenantColumn;
    private final Set<String> tenantTables;
    private final Set<String> tenantBareTables;
    private final Set<String> exemptTables;
    private final Set<String> exemptBareTables;
    private final boolean enforceAllTablesExceptExempt;
    private final boolean failClosedOnUnknownTable;
    private final boolean forbidTenantColumnUpdate;
    private final boolean allowMultiTenantIn;
    private final boolean verifyTenantContext;
    private final boolean requireTenantContext;

    public TenantIsolationRule(
            String defaultTenantColumn,
            Collection<String> tenantTables,
            Collection<String> exemptTables,
            boolean enforceAllTablesExceptExempt,
            boolean failClosedOnUnknownTable) {
        this(defaultTenantColumn, tenantTables, exemptTables, enforceAllTablesExceptExempt,
                failClosedOnUnknownTable, true, true, true, false);
    }

    /**
     * Backward-compatible 7-arg constructor with automatic {@link OptzTenantContext} verification
     * when active and {@code requireTenantContext=false}.
     *
     * @since 0.5.0
     */
    public TenantIsolationRule(
            String defaultTenantColumn,
            Collection<String> tenantTables,
            Collection<String> exemptTables,
            boolean enforceAllTablesExceptExempt,
            boolean failClosedOnUnknownTable,
            boolean forbidTenantColumnUpdate,
            boolean allowMultiTenantIn) {
        this(defaultTenantColumn, tenantTables, exemptTables, enforceAllTablesExceptExempt,
                failClosedOnUnknownTable, forbidTenantColumnUpdate, allowMultiTenantIn, true, false);
    }

    /**
     * Full constructor controlling tenant column update protection, multi-tenant {@code IN} /
     * {@code = ANY(?)} predicates, and runtime {@link OptzTenantContext} anti-IDOR verification.
     *
     * @since 0.5.0
     */
    public TenantIsolationRule(
            String defaultTenantColumn,
            Collection<String> tenantTables,
            Collection<String> exemptTables,
            boolean enforceAllTablesExceptExempt,
            boolean failClosedOnUnknownTable,
            boolean forbidTenantColumnUpdate,
            boolean allowMultiTenantIn,
            boolean verifyTenantContext,
            boolean requireTenantContext) {
        String col = defaultTenantColumn == null || defaultTenantColumn.isBlank()
                ? DEFAULT_TENANT_COLUMN
                : defaultTenantColumn.trim().toLowerCase(Locale.ROOT);
        this.defaultTenantColumn = col;
        this.tenantTables = normalizeSet(tenantTables);
        this.tenantBareTables = bareNamesOf(this.tenantTables);
        this.exemptTables = normalizeSet(exemptTables);
        this.exemptBareTables = bareNamesOf(this.exemptTables);
        this.enforceAllTablesExceptExempt = enforceAllTablesExceptExempt;
        this.failClosedOnUnknownTable = failClosedOnUnknownTable;
        this.forbidTenantColumnUpdate = forbidTenantColumnUpdate;
        this.allowMultiTenantIn = allowMultiTenantIn;
        this.verifyTenantContext = verifyTenantContext;
        this.requireTenantContext = requireTenantContext;
    }

    boolean verifyTenantContext() {
        return verifyTenantContext;
    }

    boolean requireTenantContext() {
        return requireTenantContext;
    }

    @Override
    public String id() {
        return "GUARD_TENANT_ISOLATION";
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.GUARD;
    }

    @Override
    public int order() {
        return 35;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        for (StatementInfo statement : context.info().statements()) {
            if (statement.effects().opaque()) {
                for (String table : statement.tables()) {
                    TablePolicy policy = resolvePolicy(table, schema);
                    if (policy.kind == PolicyKind.TENANT_SCOPED || policy.kind == PolicyKind.UNKNOWN_FAIL_CLOSED) {
                        return RuleResult.block(
                                "opaque statement targets tenant-scoped table: " + truncate(table),
                                "Use an explicit parameterised query with a conjunctive tenant predicate");
                    }
                }
            }

            Set<String> verifiedMutatedTables = null;
            for (QueryScopeInfo scope : statement.scopes()) {
                if (scope.kind() != StatementKind.SELECT
                        && scope.kind() != StatementKind.UPDATE
                        && scope.kind() != StatementKind.DELETE) {
                    continue;
                }
                Map<String, String> instances = scope.tableInstances();
                if (!instances.isEmpty()) {
                    for (Map.Entry<String, String> entry : instances.entrySet()) {
                        RuleResult violation = checkTableInstance(
                                scope, entry.getKey(), entry.getValue(), schema, context.paramHints());
                        if (violation != null) {
                            return violation;
                        }
                        if (scope.kind() == StatementKind.UPDATE || scope.kind() == StatementKind.DELETE) {
                            if (verifiedMutatedTables == null) {
                                verifiedMutatedTables = new HashSet<>();
                            }
                            verifiedMutatedTables.add(TableColumnAllowlistRule.normalizeIdentifier(entry.getValue()));
                        }
                    }
                } else {
                    for (String table : scope.tables()) {
                        String key = TableColumnAllowlistRule.normalizeIdentifier(table);
                        RuleResult violation = checkTableInstance(
                                scope, key, table, schema, context.paramHints());
                        if (violation != null) {
                            return violation;
                        }
                    }
                }
            }

            // Always block unscoped mutations (ON CONFLICT DO UPDATE, MERGE, TRUNCATE, DROP, ALTER,
            // SELECT INTO, COPY FROM) regardless of sibling UPDATE/DELETE CTEs on the same table.
            for (String modified : statement.unscopedModifiedTables()) {
                TablePolicy policy = resolvePolicy(modified, schema);
                if (policy.kind == PolicyKind.TENANT_SCOPED) {
                    return RuleResult.block(
                            "non-scoped mutation (" + statement.kind()
                                    + ") on tenant-scoped table '" + truncate(modified) + "' is forbidden",
                            "Use a tenant-scoped UPDATE/DELETE with AND " + policy.tenantColumn + " = ?");
                }
                if (policy.kind == PolicyKind.UNKNOWN_FAIL_CLOSED) {
                    return RuleResult.block(
                            "table '" + truncate(modified) + "' metadata is unavailable under fail-closed tenant policy",
                            "Pre-warm schema metadata or declare the table explicitly under sql-optz.packs.saas");
                }
            }

            // Backward-compatible fallback for synthetic StatementInfo built without unscopedModifiedTables.
            for (String modified : statement.modifiedTables()) {
                String normMod = TableColumnAllowlistRule.normalizeIdentifier(modified);
                if (verifiedMutatedTables != null && verifiedMutatedTables.contains(normMod)) {
                    continue;
                }
                TablePolicy policy = resolvePolicy(modified, schema);
                if (policy.kind == PolicyKind.TENANT_SCOPED) {
                    return RuleResult.block(
                            "non-scoped mutation (" + statement.kind()
                                    + ") on tenant-scoped table '" + truncate(modified) + "' is forbidden",
                            "Use a tenant-scoped UPDATE/DELETE with AND " + policy.tenantColumn + " = ?");
                }
                if (policy.kind == PolicyKind.UNKNOWN_FAIL_CLOSED) {
                    return RuleResult.block(
                            "table '" + truncate(modified) + "' metadata is unavailable under fail-closed tenant policy",
                            "Pre-warm schema metadata or declare the table explicitly under sql-optz.packs.saas");
                }
            }
        }
        return RuleResult.pass();
    }

    private RuleResult checkTableInstance(
            QueryScopeInfo scope,
            String instanceKey,
            String rawTable,
            SchemaMetadata schema,
            ParamHints paramHints) {
        TablePolicy policy = resolvePolicy(rawTable, schema);
        if (policy.kind == PolicyKind.UNKNOWN_FAIL_CLOSED) {
            return RuleResult.block(
                    "table '" + truncate(rawTable) + "' metadata is unavailable under fail-closed tenant policy",
                    "Pre-warm schema metadata or declare the table explicitly under sql-optz.packs.saas");
        }
        if (policy.kind != PolicyKind.TENANT_SCOPED) {
            return null;
        }
        if (requireTenantContext && !OptzTenantContext.isActive()) {
            return RuleResult.block(
                    "missing active OptzTenantContext for tenant-scoped table '" + truncate(rawTable) + "'",
                    "Bind the authenticated tenant via OptzTenantContext.open(tenantId) before executing queries");
        }
        if (forbidTenantColumnUpdate && scope.kind() == StatementKind.UPDATE
                && updatesTenantColumn(scope, instanceKey, policy.tenantColumn)) {
            return RuleResult.block(
                    "UPDATE on tenant-scoped table '" + truncate(rawTable)
                            + "' cannot reassign discriminator column " + policy.tenantColumn,
                    "Remove " + policy.tenantColumn + " from the UPDATE SET clause to prevent cross-tenant row hijacking");
        }
        if (!hasConjunctiveTenantEquality(scope, instanceKey, policy.tenantColumn)) {
            return RuleResult.block(
                    "tenant-scoped table '" + truncate(rawTable)
                            + "' queried without conjunctive " + policy.tenantColumn + " equality predicate",
                    "Add AND " + policy.tenantColumn
                            + " = ? inside every SELECT/UPDATE/DELETE scope (including CTEs/subqueries/self-joins)");
        }
        if (!allowMultiTenantIn && isOnlyMultiValueConstrained(scope, instanceKey, policy.tenantColumn)) {
            return RuleResult.block(
                    "tenant-scoped table '" + truncate(rawTable)
                            + "' uses multi-value IN/ANY on " + policy.tenantColumn
                            + " under strict single-tenant policy",
                    "Use single-tenant equality AND " + policy.tenantColumn + " = ? or set allow-multi-tenant-in=true");
        }
        if (verifyTenantContext && OptzTenantContext.isActive()) {
            BoundColumnValues bound = findConjunctiveBoundValues(scope, instanceKey, policy.tenantColumn);
            RuleResult idorViolation = verifyBoundTenantValues(rawTable, policy.tenantColumn, bound, paramHints);
            if (idorViolation != null) {
                return idorViolation;
            }
        }
        return null;
    }

    private static BoundColumnValues findConjunctiveBoundValues(
            QueryScopeInfo scope, String instanceKey, String tenantColumn) {
        BoundColumnValues merged = BoundColumnValues.EMPTY;
        for (Map.Entry<ColumnRef, BoundColumnValues> entry : scope.conjunctiveBoundValues().entrySet()) {
            ColumnRef ref = entry.getKey();
            if (!ref.column().equalsIgnoreCase(tenantColumn)) {
                continue;
            }
            if (ref.table() == null || ref.table().equals(instanceKey)) {
                merged = merged.merge(entry.getValue());
            }
        }
        return merged;
    }

    /**
     * Verifies that every literal hash and bound JDBC parameter index for {@code tenantColumn}
     * matches the active {@link OptzTenantContext} (zero-literal anti-IDOR enforcement).
     */
    static RuleResult verifyBoundTenantValues(
            String rawTable,
            String tenantColumn,
            BoundColumnValues bound,
            ParamHints paramHints) {
        if (bound == null || bound.isEmpty() || bound.hasUnverifiableBinding()) {
            return RuleResult.block(
                    "cross-tenant IDOR guard: unable to verify bound value for " + tenantColumn
                            + " on table '" + truncate(rawTable) + "' against active OptzTenantContext",
                    "Bind the authenticated tenant value via a positional JDBC parameter (?) or matching scalar literal");
        }
        for (String litHash : bound.literalHashes()) {
            if (!OptzTenantContext.matchesHash(litHash)) {
                return RuleResult.block(
                        "cross-tenant IDOR blocked: SQL literal for " + tenantColumn
                                + " on table '" + truncate(rawTable) + "' does not match active OptzTenantContext",
                        "Always scope queries to the authenticated tenant from OptzTenantContext.currentTenant()");
            }
        }
        ParamHints hints = paramHints == null ? ParamHints.EMPTY : paramHints;
        for (Integer paramIdx : bound.paramIndexes()) {
            if (hints.isTenantMismatched(paramIdx) || !hints.isTenantMatched(paramIdx)) {
                return RuleResult.block(
                        "cross-tenant IDOR blocked: bound parameter ?" + paramIdx + " for " + tenantColumn
                                + " on table '" + truncate(rawTable) + "' does not match active OptzTenantContext",
                        "Bind parameter ?" + paramIdx + " from the authenticated session tenant rather than user input");
            }
        }
        return null;
    }

    private static boolean updatesTenantColumn(QueryScopeInfo scope, String instanceKey, String requiredCol) {
        for (ColumnRef ref : scope.updateTargetColumns()) {
            if (!ref.column().equalsIgnoreCase(requiredCol)) {
                continue;
            }
            if (ref.table() == null || ref.table().equals(instanceKey)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isOnlyMultiValueConstrained(QueryScopeInfo scope, String instanceKey, String requiredCol) {
        for (ColumnRef ref : scope.multiValueEqualityColumns()) {
            if (!ref.column().equalsIgnoreCase(requiredCol)) {
                continue;
            }
            if (ref.table() == null || ref.table().equals(instanceKey)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolves the tenant policy for {@code rawTable} with at most one identifier normalisation and
     * at most one {@link SchemaMetadata#findTable} lookup. Shared with {@link TenantInsertRequiredRule}.
     *
     * <p>Fail-closed precedence: if a table carries BOTH {@code @sqloptz:tenant-scoped} and
     * {@code @sqloptz:global}, {@code @sqloptz:tenant-scoped} wins.
     */
    TablePolicy resolvePolicy(String rawTable, SchemaMetadata schema) {
        String norm = TableColumnAllowlistRule.normalizeIdentifier(rawTable);
        String schemaTable = stripCatalog(norm);
        String bare = stripSchema(norm);

        // Explicit YAML tenant-tables always take precedence over unknown metadata.
        // Check trailing schema.table so 3-part catalog.schema.table matches 2-part schema.table config.
        boolean inConfiguredTenant = tenantTables.contains(norm)
                || tenantTables.contains(schemaTable)
                || tenantTables.contains(bare)
                || (norm.indexOf('.') < 0 && tenantBareTables.contains(bare));
        boolean inConfiguredExempt = exemptTables.contains(norm)
                || exemptTables.contains(schemaTable)
                || exemptTables.contains(bare)
                || (norm.indexOf('.') < 0 && exemptBareTables.contains(bare));

        Optional<TableMetadata> meta = (schema != null && schema != SchemaMetadata.EMPTY)
                ? schema.findTable(rawTable)
                : Optional.empty();
        if (meta.isPresent()) {
            TableMetadata tm = meta.get();
            // Fail-closed: @sqloptz:tenant-scoped beats @sqloptz:global if both appear in a comment.
            if (tm.hasSemanticTag(TAG_TENANT_SCOPED)) {
                String override = tm.semanticTagArgument(TAG_TENANT_SCOPED);
                String col = isValidColumnIdentifier(override) ? override : defaultTenantColumn;
                return TablePolicy.scoped(col);
            }
            if (tm.hasSemanticTag(TAG_GLOBAL)) {
                return TablePolicy.EXEMPT;
            }
            // Check canonical schema.table against configured lists when query used unqualified name.
            String canonical = tm.schema() + "." + tm.tableName();
            if (tenantTables.contains(canonical)) {
                return TablePolicy.scoped(defaultTenantColumn);
            }
            if (exemptTables.contains(canonical)) {
                return TablePolicy.EXEMPT;
            }
        }

        if (inConfiguredTenant) {
            return TablePolicy.scoped(defaultTenantColumn);
        }
        if (inConfiguredExempt) {
            return TablePolicy.EXEMPT;
        }
        if (enforceAllTablesExceptExempt) {
            return TablePolicy.scoped(defaultTenantColumn);
        }
        if (failClosedOnUnknownTable && meta.isEmpty()) {
            return TablePolicy.UNKNOWN_FAIL_CLOSED;
        }
        return TablePolicy.UNSCOPED;
    }

    private static boolean hasConjunctiveTenantEquality(
            QueryScopeInfo scope,
            String instanceKey,
            String requiredCol) {
        for (ColumnRef ref : scope.conjunctiveEqualityColumns()) {
            if (!ref.column().equalsIgnoreCase(requiredCol)) {
                continue;
            }
            String refTable = ref.table();
            if (refTable == null) {
                if (scope.tableInstances().size() <= 1 && scope.tables().size() == 1) {
                    return true;
                }
                continue;
            }
            if (refTable.equals(instanceKey)) {
                return true;
            }
            // Backward compatibility for synthetic QueryScopeInfo built without tableInstances
            if (scope.tableInstances().isEmpty()) {
                String normRef = TableColumnAllowlistRule.normalizeIdentifier(refTable);
                if (normRef.equals(instanceKey)
                        || (!hasExplicitSchema(normRef) && !hasExplicitSchema(instanceKey)
                                && stripSchema(normRef).equals(stripSchema(instanceKey)))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasExplicitSchema(String normalized) {
        return normalized.indexOf('.') >= 0;
    }

    private static boolean isValidColumnIdentifier(String arg) {
        if (arg == null || arg.isEmpty()) {
            return false;
        }
        for (int i = 0; i < arg.length(); i++) {
            char c = arg.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) {
                return false;
            }
        }
        return true;
    }

    static Set<String> normalizeSet(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<String> out = new HashSet<>();
        for (String item : raw) {
            if (item != null && !item.isBlank()) {
                out.add(TableColumnAllowlistRule.normalizeIdentifier(item));
            }
        }
        return Set.copyOf(out);
    }

    private static Set<String> bareNamesOf(Set<String> normalized) {
        if (normalized.isEmpty()) {
            return Set.of();
        }
        Set<String> bare = new HashSet<>();
        for (String name : normalized) {
            bare.add(stripSchema(name));
        }
        return Set.copyOf(bare);
    }

    static String stripCatalog(String normalized) {
        int lastDot = normalized.lastIndexOf('.');
        if (lastDot <= 0) {
            return normalized;
        }
        int prevDot = normalized.lastIndexOf('.', lastDot - 1);
        return prevDot >= 0 && prevDot < lastDot - 1 ? normalized.substring(prevDot + 1) : normalized;
    }

    static String stripSchema(String normalized) {
        int dot = normalized.lastIndexOf('.');
        return dot >= 0 && dot < normalized.length() - 1 ? normalized.substring(dot + 1) : normalized;
    }

    static String truncate(String raw) {
        String normalized = TableColumnAllowlistRule.normalizeIdentifier(raw);
        return normalized.length() > MAX_NAME_LENGTH
                ? normalized.substring(0, MAX_NAME_LENGTH) + "..."
                : normalized;
    }
}
