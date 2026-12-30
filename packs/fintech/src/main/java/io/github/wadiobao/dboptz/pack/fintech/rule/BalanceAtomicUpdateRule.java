package io.github.wadiobao.dboptz.pack.fintech.rule;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementKind;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.rule.guard.TableColumnAllowlistRule;
import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Prevents race conditions, lost updates, and negative-balance double-spends on monetary balance
 * columns configured via {@code balance-columns} (e.g. {@code wallets.balance}) or annotated with
 * {@code @dboptz:balance}.
 *
 * <p>Every mutation modifying a protected balance column must be a plain {@code UPDATE} that either:
 * <ol>
 *   <li>Includes a single-value conjunctive optimistic-concurrency predicate (e.g.
 *       {@code AND version = ?}, rejecting multi-value {@code IN}/{@code ANY}) <em>and</em>
 *       updates that optimistic-lock column in {@code SET} (e.g. {@code version = version + 1}), or</li>
 *   <li>Performs a strict atomic relative update ({@code SET balance = balance - ?}) paired with a
 *       conjunctive lower-bound balance predicate in {@code WHERE} ({@code AND balance >= ?}).</li>
 * </ol>
 *
 * <p>Non-scoped mutations ({@code INSERT ... ON CONFLICT DO UPDATE}, {@code MERGE}, {@code COPY FROM},
 * {@code TRUNCATE}) targeting protected balance columns or tables are blocked fail-closed.
 *
 * @since 0.5.0
 */
public final class BalanceAtomicUpdateRule implements SqlRule {

    /** Semantic column tag marking monetary balance columns directly in DB comments. */
    public static final String SEMANTIC_TAG = "balance";

    /** Default optimistic-lock column names accepted in {@code WHERE col = ?}. */
    public static final Set<String> DEFAULT_OPTIMISTIC_LOCK_COLUMNS = Set.of(
            "version", "opt_lock", "lock_version");

    private final Set<String> qualifiedBalanceColumns;
    private final Set<String> bareTableBalanceColumns;
    private final Set<String> qualifiedBalanceTables;
    private final Set<String> bareTableBalanceTables;
    private final Set<String> bareBalanceColumns;
    private final Set<String> optimisticLockColumns;
    private final boolean honorSchemaTags;

    public BalanceAtomicUpdateRule(
            Collection<String> balanceColumns,
            Collection<String> optimisticLockColumns,
            boolean honorSchemaTags) {
        Set<String> qualified = new HashSet<>();
        Set<String> bareTableCols = new HashSet<>();
        Set<String> qualTables = new HashSet<>();
        Set<String> bareTables = new HashSet<>();
        Set<String> bare = new HashSet<>();
        if (balanceColumns != null) {
            for (String item : balanceColumns) {
                if (item != null && !item.isBlank()) {
                    String norm = TableColumnAllowlistRule.normalizeIdentifier(item);
                    int lastDot = norm.lastIndexOf('.');
                    if (lastDot > 0 && lastDot < norm.length() - 1) {
                        qualified.add(norm);
                        String tablePart = norm.substring(0, lastDot);
                        String colPart = norm.substring(lastDot + 1);
                        String bareTable = stripSchema(tablePart);
                        bareTableCols.add(bareTable + "." + colPart);
                        qualTables.add(tablePart);
                        qualTables.add(stripCatalog(tablePart));
                        bareTables.add(bareTable);
                    } else {
                        bare.add(norm);
                    }
                }
            }
        }
        this.qualifiedBalanceColumns = Set.copyOf(qualified);
        this.bareTableBalanceColumns = Set.copyOf(bareTableCols);
        this.qualifiedBalanceTables = Set.copyOf(qualTables);
        this.bareTableBalanceTables = Set.copyOf(bareTables);
        this.bareBalanceColumns = Set.copyOf(bare);

        Set<String> lockCols = new HashSet<>();
        if (optimisticLockColumns != null && !optimisticLockColumns.isEmpty()) {
            for (String c : optimisticLockColumns) {
                if (c != null && !c.isBlank()) {
                    lockCols.add(TableColumnAllowlistRule.normalizeIdentifier(c));
                }
            }
        } else {
            lockCols.addAll(DEFAULT_OPTIMISTIC_LOCK_COLUMNS);
        }
        this.optimisticLockColumns = Set.copyOf(lockCols);
        this.honorSchemaTags = honorSchemaTags;
    }

    public static BalanceAtomicUpdateRule of(String... balanceColumns) {
        return new BalanceAtomicUpdateRule(Set.of(balanceColumns), DEFAULT_OPTIMISTIC_LOCK_COLUMNS, true);
    }

    @Override
    public String id() {
        return "GUARD_BALANCE_ATOMIC_UPDATE";
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.GUARD;
    }

    @Override
    public int order() {
        return 42;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        for (StatementInfo stmt : context.info().statements()) {
            Set<String> columnInspectedUnscopedTables = null;
            for (QueryScopeInfo scope : stmt.scopes()) {
                StatementKind kind = scope.kind();
                if ((kind != StatementKind.UPDATE && kind != StatementKind.INSERT && kind != StatementKind.MERGE)
                        || scope.updateTargetColumns().isEmpty()) {
                    continue;
                }
                for (ColumnRef target : scope.updateTargetColumns()) {
                    String rawTable = target.table() != null
                            ? scope.tableInstances().getOrDefault(target.table(), target.table())
                            : (scope.tables().size() == 1 ? scope.tables().iterator().next() : null);
                    if (kind != StatementKind.UPDATE && rawTable != null) {
                        if (columnInspectedUnscopedTables == null) {
                            columnInspectedUnscopedTables = new HashSet<>();
                        }
                        columnInspectedUnscopedTables.add(TableColumnAllowlistRule.normalizeIdentifier(rawTable));
                    }
                    if (!isProtectedBalanceColumn(rawTable, target.column(), schema)) {
                        continue;
                    }
                    String colLabel = rawTable != null
                            ? stripSchema(TableColumnAllowlistRule.normalizeIdentifier(rawTable)) + "." + target.column()
                            : target.column();
                    if (kind != StatementKind.UPDATE) {
                        return RuleResult.block(
                                "non-atomic " + kind + " mutation on balance column '" + colLabel
                                        + "' risks lost updates or negative balance race conditions",
                                "Use a dedicated UPDATE with atomic relative debit (SET " + target.column()
                                        + " = " + target.column() + " - ? WHERE ... AND " + target.column()
                                        + " >= ?) or optimistic locking (SET ..., version = version + 1 WHERE ... AND version = ?)");
                    }
                    if (hasOptimisticLockPredicate(scope, target.table())) {
                        continue;
                    }
                    boolean selfRef = scope.selfReferencingUpdateColumns().contains(target)
                            || hasMatchingColumn(scope.selfReferencingUpdateColumns(), target.table(), target.column());
                    boolean guardedLowerBound = hasMatchingColumn(
                            scope.conjunctiveLowerBoundColumns(), target.table(), target.column());
                    if (selfRef && guardedLowerBound) {
                        continue;
                    }
                    return RuleResult.block(
                            "non-atomic UPDATE on balance column '" + colLabel
                                    + "' risks lost updates or negative balance race conditions",
                            "Use atomic relative debit (SET " + target.column() + " = " + target.column()
                                    + " - ? WHERE ... AND " + target.column()
                                    + " >= ?) or optimistic locking (SET ..., version = version + 1 WHERE ... AND version = ?)");
                }
            }

            // Fail closed when an unscoped mutation (COPY FROM, TRUNCATE, MERGE/upsert without
            // narrowed non-balance SET targets) modifies a table carrying a protected balance column.
            for (String modified : stmt.unscopedModifiedTables()) {
                String normMod = TableColumnAllowlistRule.normalizeIdentifier(modified);
                if (columnInspectedUnscopedTables != null && columnInspectedUnscopedTables.contains(normMod)) {
                    continue;
                }
                if (tableHasProtectedBalanceColumn(modified, schema)) {
                    return RuleResult.block(
                            "unscoped mutation (" + stmt.kind()
                                    + ") on balance-protected table '" + stripSchema(normMod)
                                    + "' is forbidden",
                            "Use a guarded UPDATE with atomic relative debit or optimistic locking");
                }
            }
        }
        return RuleResult.pass();
    }

    private boolean isProtectedBalanceColumn(String rawTable, String column, SchemaMetadata schema) {
        String normCol = column.toLowerCase(Locale.ROOT);
        if (bareBalanceColumns.contains(normCol)) {
            return true;
        }
        if (rawTable != null && !qualifiedBalanceColumns.isEmpty()) {
            String normTbl = TableColumnAllowlistRule.normalizeIdentifier(rawTable);
            String schemaTbl = stripCatalog(normTbl);
            String bareTbl = stripSchema(normTbl);
            if (qualifiedBalanceColumns.contains(normTbl + "." + normCol)
                    || qualifiedBalanceColumns.contains(schemaTbl + "." + normCol)
                    || qualifiedBalanceColumns.contains(bareTbl + "." + normCol)
                    || (normTbl.indexOf('.') < 0 && bareTableBalanceColumns.contains(bareTbl + "." + normCol))) {
                return true;
            }
        }
        if (honorSchemaTags && rawTable != null && schema != null && schema != SchemaMetadata.EMPTY) {
            Optional<TableMetadata> tm = schema.findTable(rawTable);
            if (tm.isPresent()) {
                TableMetadata tableMeta = tm.get();
                if (tableMeta.columnsWithSemanticTag(SEMANTIC_TAG).contains(normCol)) {
                    return true;
                }
                if (!qualifiedBalanceColumns.isEmpty()
                        && qualifiedBalanceColumns.contains(
                                tableMeta.schema() + "." + tableMeta.tableName() + "." + normCol)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean tableHasProtectedBalanceColumn(String rawTable, SchemaMetadata schema) {
        if (rawTable == null) {
            return !bareBalanceColumns.isEmpty();
        }
        String normTbl = TableColumnAllowlistRule.normalizeIdentifier(rawTable);
        String schemaTbl = stripCatalog(normTbl);
        String bareTbl = stripSchema(normTbl);
        if (qualifiedBalanceTables.contains(normTbl)
                || qualifiedBalanceTables.contains(schemaTbl)
                || qualifiedBalanceTables.contains(bareTbl)
                || (normTbl.indexOf('.') < 0 && bareTableBalanceTables.contains(bareTbl))) {
            return true;
        }
        if (schema != null && schema != SchemaMetadata.EMPTY) {
            Optional<TableMetadata> tmOpt = schema.findTable(rawTable);
            if (tmOpt.isPresent()) {
                TableMetadata tm = tmOpt.get();
                if (honorSchemaTags && tm.hasColumnWithSemanticTag(SEMANTIC_TAG)) {
                    return true;
                }
                if (!qualifiedBalanceTables.isEmpty()
                        && qualifiedBalanceTables.contains(tm.schema() + "." + tm.tableName())) {
                    return true;
                }
                if (!bareBalanceColumns.isEmpty()) {
                    for (String col : bareBalanceColumns) {
                        if (tm.columns().containsKey(col)) {
                            return true;
                        }
                    }
                }
                return false;
            }
        }
        return !bareBalanceColumns.isEmpty();
    }

    private boolean hasOptimisticLockPredicate(QueryScopeInfo scope, String instanceKey) {
        for (ColumnRef eq : scope.conjunctiveEqualityColumns()) {
            String lockCol = eq.column().toLowerCase(Locale.ROOT);
            if (!optimisticLockColumns.contains(lockCol)) {
                continue;
            }
            if (instanceKey != null && eq.table() != null && !eq.table().equals(instanceKey)) {
                continue;
            }
            // Reject multi-value predicates (version IN (1, 2, 3) / version = ANY(?))
            if (scope.multiValueEqualityColumns().contains(eq)
                    || hasMatchingColumn(scope.multiValueEqualityColumns(), instanceKey, lockCol)) {
                continue;
            }
            // Require the optimistic-lock column to also be incremented/updated in SET
            if (hasMatchingColumn(scope.updateTargetColumns(), instanceKey, lockCol)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasMatchingColumn(Set<ColumnRef> refs, String instanceKey, String column) {
        for (ColumnRef ref : refs) {
            if (!ref.column().equalsIgnoreCase(column)) {
                continue;
            }
            if (instanceKey == null || ref.table() == null || ref.table().equals(instanceKey)) {
                return true;
            }
        }
        return false;
    }

    private static String stripCatalog(String normalized) {
        int lastDot = normalized.lastIndexOf('.');
        if (lastDot <= 0) {
            return normalized;
        }
        int prevDot = normalized.lastIndexOf('.', lastDot - 1);
        return prevDot >= 0 && prevDot < lastDot - 1 ? normalized.substring(prevDot + 1) : normalized;
    }

    private static String stripSchema(String normalized) {
        int dot = normalized.lastIndexOf('.');
        return dot >= 0 && dot < normalized.length() - 1 ? normalized.substring(dot + 1) : normalized;
    }
}
