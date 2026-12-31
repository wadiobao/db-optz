package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Advises when an {@code OR} predicate spans multiple tables (in {@code WHERE} or {@code JOIN ON})
 * — preventing PostgreSQL from using index-backed join paths — or filters an unindexed column in a
 * single-table {@code OR} on a large table.
 *
 * <p>Suppresses false positives on single-table {@code WHERE a = ? OR b = ?} when <em>every</em>
 * {@code OR}-filtered column already has a leading B-tree index (PostgreSQL efficiently combines
 * them via {@code BitmapOr}).
 *
 * @since 0.6.0
 */
public final class CrossTableOrJoinRule implements SqlRule {

    public static final String RULE_ID = "OPT_CROSS_TABLE_OR_JOIN";
    public static final long DEFAULT_MIN_SINGLE_TABLE_ROWS = 10_000L;

    private final long minSingleTableRows;

    /** Creates the rule with default single-table row threshold ({@value #DEFAULT_MIN_SINGLE_TABLE_ROWS}). */
    public CrossTableOrJoinRule() {
        this(DEFAULT_MIN_SINGLE_TABLE_ROWS);
    }

    /** Creates the rule with a custom single-table row threshold. */
    public CrossTableOrJoinRule(long minSingleTableRows) {
        this.minSingleTableRows = Math.max(0L, minSingleTableRows);
    }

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
        return 225;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        for (StatementInfo stmt : context.info().statements()) {
            // 1. OR inside JOIN ON across tables always degrades join planning (nested-loop / full scan).
            for (QueryScopeInfo scope : stmt.scopes()) {
                if (scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_OR_CROSS_TABLE_JOIN_ON)) {
                    return RuleResult.report(
                            Severity.WARN,
                            "JOIN ON clause contains an OR predicate across tables, blocking Hash/Merge Join and index lookups",
                            "Split the disjunctive JOIN into UNION ALL branches (guarding branch 2 with "
                                    + "AND NOT COALESCE(<branch1_cond>, FALSE) to preserve 3VL deduplication)");
                }
            }

            if (stmt.orPredicateColumns().isEmpty()) {
                continue;
            }
            QueryScopeInfo outerScope = stmt.scopes().isEmpty() ? null : stmt.scopes().get(stmt.scopes().size() - 1);

            // 2. Check whether OR predicate columns span >= 2 distinct base tables IN THE SAME MULTI-TABLE SCOPE.
            // Prevents false positives on UNION ALL / multi-CTE queries where separate single-table scopes each have a local OR.
            Set<String> orTables = new LinkedHashSet<>();
            for (ColumnRef ref : stmt.orPredicateColumns()) {
                String t = SqlOptimizerSupport.resolveBaseTable(ref.table(), outerScope, stmt);
                if (t != null) {
                    orTables.add(SqlOptimizerSupport.stripSchema(t).toLowerCase(Locale.ROOT));
                }
            }
            if (orTables.size() >= 2 && hasMultiTableScopeCovering(stmt, orTables)) {
                Set<String> safeTables = new LinkedHashSet<>();
                for (String t : orTables) {
                    safeTables.add(SqlOptimizerSupport.sanitize(t));
                }
                return RuleResult.report(
                        Severity.WARN,
                        "OR predicate spans multiple tables (" + String.join(", ", safeTables)
                                + "), preventing PostgreSQL from pushing index scans into each table",
                        "Rewrite as UNION ALL of indexed branches (add AND NOT COALESCE(<branch1_cond>, FALSE) "
                                + "on the second branch to avoid duplicates under SQL 3VL)");
            }

            // 3. Single-table OR: only flag on single-scope queries when at least one branch column
            // lacks a B-tree leading index on a non-trivial table (when ALL branches are indexed,
            // PostgreSQL uses BitmapOr cleanly; skipping multi-scope avoids cross-branch misattribution).
            if (orTables.size() == 1 && stmt.scopes().size() == 1 && schema != SchemaMetadata.EMPTY) {
                String singleTable = orTables.iterator().next();
                Optional<TableMetadata> tmOpt = schema.findTable(singleTable);
                if (tmOpt.isEmpty()) {
                    continue;
                }
                TableMetadata tm = tmOpt.get();
                if (tm.stats().estimatedRows() < minSingleTableRows) {
                    continue;
                }
                for (ColumnRef ref : stmt.orPredicateColumns()) {
                    String col = ref.column().toLowerCase(Locale.ROOT);
                    if (!tm.hasBtreeLeadingIndex(col)) {
                        String safeTbl = SqlOptimizerSupport.sanitize(tm.tableName());
                        String safeCol = SqlOptimizerSupport.sanitize(col);
                        return RuleResult.report(
                                Severity.WARN,
                                "OR predicate on '" + safeTbl + "." + safeCol
                                        + "' has no B-tree leading index on a large table (~"
                                        + tm.stats().estimatedRows() + " rows), preventing BitmapOr index scans",
                                "Add a B-tree index on " + safeTbl + "(" + safeCol
                                        + ") to enable BitmapOr, or split into indexed UNION ALL branches");
                    }
                }
            }
        }
        return RuleResult.pass();
    }

    private static boolean hasMultiTableScopeCovering(StatementInfo stmt, Set<String> orTables) {
        for (QueryScopeInfo scope : stmt.scopes()) {
            if (scope.tables().size() < 2) {
                continue;
            }
            int matched = 0;
            for (String tbl : scope.tables()) {
                if (orTables.contains(SqlOptimizerSupport.stripSchema(tbl).toLowerCase(Locale.ROOT))) {
                    if (++matched >= 2) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
