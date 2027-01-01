package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.OrderByItem;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Advises when a multi-column {@code ORDER BY} mixes sort directions ({@code ASC} and {@code DESC})
 * or uses non-default {@code NULLS FIRST}/{@code NULLS LAST} ordering without a matching B-tree
 * index in {@code pg_index.indoption}.
 *
 * <p>Never flags single-column {@code ORDER BY col DESC} or queries whose leading sort columns are
 * fixed by single-value equality (leaving at most 1 free sort column), because PostgreSQL serves
 * uniform-direction sorts via free backward B-tree index scans.
 *
 * @since 0.6.0
 */
public final class MixedDirectionOrderByRule implements SqlRule {

    public static final String RULE_ID = "OPT_MIXED_DIRECTION_ORDER_BY";

    @Override
    public String id() {
        return RULE_ID;
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.LINT;
    }

    @Override
    public int order() {
        return 210;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        for (StatementInfo stmt : context.info().statements()) {
            for (QueryScopeInfo scope : stmt.scopes()) {
                List<OrderByItem> items = scope.orderByItems();
                if (items.size() < 2) {
                    continue;
                }
                // Zero-allocation fast-path: skip uniform-direction default-NULLS sorts (e.g. Keyset Pagination)
                // before allocating any HashSet or ArrayList on the hot path.
                if (!hasMixedDirectionOrNonDefaultNulls(items)) {
                    continue;
                }

                // Resolve target table if all sort items belong to one base table (prevents cross-table
                // column collisions where WHERE c.status = ? wrongly marks o.status as equality-fixed).
                String allItemsTable = resolveSingleOrderByTable(items, scope, stmt);

                // Identify single-value equality-fixed columns on the matching table (exclude multi-value IN).
                Set<String> singleEqCols = null;
                if (!scope.conjunctiveEqualityColumns().isEmpty()) {
                    for (ColumnRef eq : scope.conjunctiveEqualityColumns()) {
                        if (scope.multiValueEqualityColumns().contains(eq)) {
                            continue;
                        }
                        if (allItemsTable != null
                                && !SqlOptimizerSupport.belongsToTable(eq, allItemsTable, scope, stmt)) {
                            continue;
                        }
                        if (singleEqCols == null) {
                            singleEqCols = new HashSet<>();
                        }
                        singleEqCols.add(eq.column().toLowerCase(Locale.ROOT));
                    }
                }
                List<OrderByItem> freeSortItems;
                if (singleEqCols == null) {
                    freeSortItems = items;
                } else {
                    freeSortItems = new ArrayList<>(items.size());
                    for (OrderByItem item : items) {
                        if (!singleEqCols.contains(item.column().toLowerCase(Locale.ROOT))) {
                            freeSortItems.add(item);
                        }
                    }
                    // Single free sort column -> PostgreSQL backward index scan is free!
                    if (freeSortItems.size() < 2 || !hasMixedDirectionOrNonDefaultNulls(freeSortItems)) {
                        continue;
                    }
                }

                String targetTable = allItemsTable != null
                        ? allItemsTable
                        : resolveSingleOrderByTable(freeSortItems, scope, stmt);
                if (targetTable != null && schema != SchemaMetadata.EMPTY) {
                    Optional<TableMetadata> tmOpt = schema.findTable(targetTable);
                    if (tmOpt.isPresent()
                            && SqlOptimizerSupport.hasMatchingBtreeForSort(
                                    tmOpt.get(),
                                    freeSortItems,
                                    singleEqCols == null ? Set.of() : singleEqCols)) {
                        continue;
                    }
                }

                StringJoiner spec = new StringJoiner(", ");
                for (OrderByItem item : freeSortItems) {
                    StringBuilder part = new StringBuilder(SqlOptimizerSupport.sanitize(item.column()))
                            .append(item.descending() ? " DESC" : " ASC");
                    if (item.nullsOrder() == OrderByItem.NullsOrder.FIRST) {
                        part.append(" NULLS FIRST");
                    } else if (item.nullsOrder() == OrderByItem.NullsOrder.LAST) {
                        part.append(" NULLS LAST");
                    }
                    spec.add(part);
                }
                String tblLabel = targetTable != null ? SqlOptimizerSupport.sanitize(targetTable) : "<table>";
                return RuleResult.report(
                        Severity.WARN,
                        "Multi-column ORDER BY (" + spec + ") mixes directions or uses non-default NULLS ordering, "
                                + "preventing a standard uniform B-tree index from eliminating Sort",
                        "Create a direction-matched B-tree index: CREATE INDEX CONCURRENTLY ON "
                                + tblLabel + " (" + spec + ")");
            }
        }
        return RuleResult.pass();
    }

    private static boolean hasMixedDirectionOrNonDefaultNulls(List<OrderByItem> items) {
        boolean hasAsc = false;
        boolean hasDesc = false;
        for (OrderByItem item : items) {
            if (item.descending()) {
                hasDesc = true;
                if (item.nullsOrder() == OrderByItem.NullsOrder.LAST) {
                    return true;
                }
            } else {
                hasAsc = true;
                if (item.nullsOrder() == OrderByItem.NullsOrder.FIRST) {
                    return true;
                }
            }
            if (hasAsc && hasDesc) {
                return true;
            }
        }
        return false;
    }

    private static String resolveSingleOrderByTable(
            List<OrderByItem> items, QueryScopeInfo scope, StatementInfo stmt) {
        String resolved = null;
        for (OrderByItem item : items) {
            String t = SqlOptimizerSupport.resolveBaseTable(item.table(), scope, stmt);
            if (t == null) {
                return null;
            }
            if (resolved == null) {
                resolved = t;
            } else if (!SqlOptimizerSupport.matchesTableName(resolved, t)) {
                return null;
            }
        }
        return resolved;
    }
}
