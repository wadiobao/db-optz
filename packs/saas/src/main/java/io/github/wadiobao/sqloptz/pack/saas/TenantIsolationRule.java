package io.github.wadiobao.sqloptz.pack.saas;

import io.github.wadiobao.sqloptz.api.ColumnRef;
import io.github.wadiobao.sqloptz.api.QueryScopeInfo;
import io.github.wadiobao.sqloptz.api.RuleCategory;
import io.github.wadiobao.sqloptz.api.RuleContext;
import io.github.wadiobao.sqloptz.api.RuleResult;
import io.github.wadiobao.sqloptz.api.SqlRule;
import io.github.wadiobao.sqloptz.api.StatementInfo;
import io.github.wadiobao.sqloptz.api.StatementKind;
import io.github.wadiobao.sqloptz.api.metadata.SchemaMetadata;
import io.github.wadiobao.sqloptz.api.metadata.TableMetadata;
import io.github.wadiobao.sqloptz.rule.guard.TableColumnAllowlistRule;
import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Enforces fail-closed multi-tenant data isolation by requiring a top-level conjunctive
 * ({@code AND}) equality predicate on {@code tenant_id} (or a table-specific column annotated via
 * {@code @sqloptz:tenant-scoped(col)}) in every {@code SELECT}, {@code UPDATE}, and {@code DELETE}
 * query scope—including CTEs, subqueries, and multi-table joins.
 *
 * <p>Deliberately rejects {@code OR} bypasses ({@code WHERE tenant_id = ? OR status = 'PUBLIC'}),
 * self-comparison tautologies ({@code WHERE tenant_id = tenant_id}), outer-query filters that leave
 * an inner CTE/subquery unconstrained, and joins where a tenant-scoped table is neither filtered
 * nor linked by an {@code INNER JOIN} equality on the tenant column.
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

    private final String defaultTenantColumn;
    private final Set<String> tenantTables;
    private final Set<String> exemptTables;
    private final boolean enforceAllTablesExceptExempt;
    private final boolean failClosedOnUnknownTable;

    public TenantIsolationRule(
            String defaultTenantColumn,
            Collection<String> tenantTables,
            Collection<String> exemptTables,
            boolean enforceAllTablesExceptExempt,
            boolean failClosedOnUnknownTable) {
        String col = defaultTenantColumn == null || defaultTenantColumn.isBlank()
                ? DEFAULT_TENANT_COLUMN
                : defaultTenantColumn.trim().toLowerCase(Locale.ROOT);
        this.defaultTenantColumn = col;
        this.tenantTables = normalizeSet(tenantTables);
        this.exemptTables = normalizeSet(exemptTables);
        this.enforceAllTablesExceptExempt = enforceAllTablesExceptExempt;
        this.failClosedOnUnknownTable = failClosedOnUnknownTable;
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
                    if (requiredTenantColumn(table, schema) != null) {
                        return RuleResult.block(
                                "opaque statement targets tenant-scoped table: " + truncate(table),
                                "Use an explicit parameterised query with a conjunctive tenant predicate");
                    }
                }
            }
            for (QueryScopeInfo scope : statement.scopes()) {
                if (scope.kind() != StatementKind.SELECT
                        && scope.kind() != StatementKind.UPDATE
                        && scope.kind() != StatementKind.DELETE) {
                    continue;
                }
                for (String table : scope.tables()) {
                    String requiredCol = requiredTenantColumn(table, schema);
                    if (requiredCol == null) {
                        if (failClosedOnUnknownTable
                                && !isExempt(table, schema)
                                && (schema == null || schema.findTable(table).isEmpty())) {
                            return RuleResult.block(
                                    "table '" + truncate(table) + "' metadata is unavailable under fail-closed tenant policy",
                                    "Pre-warm schema metadata or declare the table explicitly under sql-optz.packs.saas");
                        }
                        continue;
                    }
                    if (!hasConjunctiveTenantEquality(scope, table, requiredCol)) {
                        return RuleResult.block(
                                "tenant-scoped table '" + truncate(table)
                                        + "' queried without conjunctive " + requiredCol + " equality predicate",
                                "Add AND " + requiredCol + " = ? inside every SELECT/UPDATE/DELETE scope (including CTEs/subqueries)");
                    }
                }
            }
        }
        return RuleResult.pass();
    }

    /**
     * Resolves the required tenant column for {@code rawTable}, or {@code null} if the table is not
     * tenant-scoped. Shared with {@link TenantInsertRequiredRule}.
     */
    String requiredTenantColumn(String rawTable, SchemaMetadata schema) {
        if (isExempt(rawTable, schema)) {
            return null;
        }
        if (schema != null && schema != SchemaMetadata.EMPTY) {
            Optional<TableMetadata> meta = schema.findTable(rawTable);
            if (meta.isPresent()) {
                TableMetadata tm = meta.get();
                if (tm.hasSemanticTag(TAG_TENANT_SCOPED)) {
                    String override = tm.semanticTagArgument(TAG_TENANT_SCOPED);
                    return override != null ? override : defaultTenantColumn;
                }
            }
        }
        String norm = TableColumnAllowlistRule.normalizeIdentifier(rawTable);
        if (tenantTables.contains(norm) || tenantTables.contains(stripSchema(norm))) {
            return defaultTenantColumn;
        }
        return enforceAllTablesExceptExempt ? defaultTenantColumn : null;
    }

    boolean isExempt(String rawTable, SchemaMetadata schema) {
        String norm = TableColumnAllowlistRule.normalizeIdentifier(rawTable);
        if (exemptTables.contains(norm) || exemptTables.contains(stripSchema(norm))) {
            return true;
        }
        if (schema != null && schema != SchemaMetadata.EMPTY) {
            Optional<TableMetadata> meta = schema.findTable(rawTable);
            return meta.isPresent() && meta.get().hasSemanticTag(TAG_GLOBAL);
        }
        return false;
    }

    private static boolean hasConjunctiveTenantEquality(
            QueryScopeInfo scope,
            String rawTable,
            String requiredCol) {
        String normTable = TableColumnAllowlistRule.normalizeIdentifier(rawTable);
        String bareTable = stripSchema(normTable);
        for (ColumnRef ref : scope.conjunctiveEqualityColumns()) {
            if (!ref.column().equalsIgnoreCase(requiredCol)) {
                continue;
            }
            if (ref.table() == null) {
                // Only accept unqualified column if this scope references a single table.
                if (scope.tables().size() == 1) {
                    return true;
                }
                continue;
            }
            String refTable = TableColumnAllowlistRule.normalizeIdentifier(ref.table());
            if (refTable.equals(normTable) || stripSchema(refTable).equals(bareTable)) {
                return true;
            }
        }
        return false;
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
