package io.github.wadiobao.dboptz.pack.fintech.rule;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementKind;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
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
 * <p>Every {@code UPDATE} modifying a protected balance column must either:
 * <ol>
 *   <li>Include a conjunctive optimistic-concurrency predicate (e.g. {@code AND version = ?}), or</li>
 *   <li>Perform an atomic relative update ({@code SET balance = balance - ?}) paired with a
 *       conjunctive balance predicate in {@code WHERE} ({@code AND balance >= ?}).</li>
 * </ol>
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
    private final Set<String> bareBalanceColumns;
    private final Set<String> optimisticLockColumns;
    private final boolean honorSchemaTags;

    public BalanceAtomicUpdateRule(
            Collection<String> balanceColumns,
            Collection<String> optimisticLockColumns,
            boolean honorSchemaTags) {
        Set<String> qualified = new HashSet<>();
        Set<String> bare = new HashSet<>();
        if (balanceColumns != null) {
            for (String item : balanceColumns) {
                if (item != null && !item.isBlank()) {
                    String norm = TableColumnAllowlistRule.normalizeIdentifier(item);
                    if (norm.indexOf('.') >= 0) {
                        qualified.add(norm);
                    } else {
                        bare.add(norm);
                    }
                }
            }
        }
        this.qualifiedBalanceColumns = Set.copyOf(qualified);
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
            for (QueryScopeInfo scope : stmt.scopes()) {
                if (scope.kind() != StatementKind.UPDATE || scope.updateTargetColumns().isEmpty()) {
                    continue;
                }
                for (ColumnRef target : scope.updateTargetColumns()) {
                    String rawTable = target.table() != null
                            ? scope.tableInstances().getOrDefault(target.table(), target.table())
                            : (scope.tables().size() == 1 ? scope.tables().iterator().next() : null);
                    if (!isProtectedBalanceColumn(rawTable, target.column(), schema)) {
                        continue;
                    }
                    if (hasOptimisticLockPredicate(scope, target.table())) {
                        continue;
                    }
                    boolean selfRef = scope.selfReferencingUpdateColumns().contains(target)
                            || hasMatchingColumn(scope.selfReferencingUpdateColumns(), target.table(), target.column());
                    boolean guardedInWhere = hasMatchingColumn(
                            scope.conjunctiveFilterColumns(), target.table(), target.column());
                    if (selfRef && guardedInWhere) {
                        continue;
                    }
                    String colLabel = rawTable != null
                            ? stripSchema(TableColumnAllowlistRule.normalizeIdentifier(rawTable)) + "." + target.column()
                            : target.column();
                    return RuleResult.block(
                            "non-atomic UPDATE on balance column '" + colLabel
                                    + "' risks lost updates or negative balance race conditions",
                            "Use atomic relative debit (SET " + target.column() + " = " + target.column()
                                    + " - ? WHERE ... AND " + target.column()
                                    + " >= ?) or optimistic locking (AND version = ?)");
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
            String bareTbl = stripSchema(normTbl);
            if (qualifiedBalanceColumns.contains(normTbl + "." + normCol)
                    || qualifiedBalanceColumns.contains(bareTbl + "." + normCol)) {
                return true;
            }
        }
        if (honorSchemaTags && rawTable != null && schema != null && schema != SchemaMetadata.EMPTY) {
            Optional<TableMetadata> tm = schema.findTable(rawTable);
            if (tm.isPresent()) {
                ColumnMetadata cm = tm.get().columns().get(normCol);
                if (cm != null && cm.hasSemanticTag(SEMANTIC_TAG)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasOptimisticLockPredicate(QueryScopeInfo scope, String instanceKey) {
        for (ColumnRef eq : scope.conjunctiveEqualityColumns()) {
            if (!optimisticLockColumns.contains(eq.column().toLowerCase(Locale.ROOT))) {
                continue;
            }
            if (instanceKey == null || eq.table() == null || eq.table().equals(instanceKey)) {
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

    private static String stripSchema(String normalized) {
        int dot = normalized.lastIndexOf('.');
        return dot >= 0 && dot < normalized.length() - 1 ? normalized.substring(dot + 1) : normalized;
    }
}
