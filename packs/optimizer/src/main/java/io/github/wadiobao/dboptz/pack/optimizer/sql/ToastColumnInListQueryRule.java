package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementKind;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Advises when a multi-row {@code SELECT} list query projects wide/TOASTed PostgreSQL columns
 * ({@code text}, {@code jsonb}, {@code json}, {@code bytea}, {@code xml}, arrays with
 * {@code pg_stats.avg_width > 512} bytes), catching the classic ORM entity-hydration anti-pattern
 * that triggers random TOAST table decompression I/O across list pages.
 *
 * <p>Skips single-row PK/UNIQUE point lookups and small top-K queries ({@code LIMIT <= 20}).
 *
 * @since 0.6.0
 */
public final class ToastColumnInListQueryRule implements SqlRule {

    public static final String RULE_ID = "OPT_TOAST_COLUMN_IN_LIST_QUERY";
    public static final int DEFAULT_AVG_WIDTH_BYTES = 512;
    public static final long DEFAULT_MIN_ROWS = 1_000L;
    public static final long DEFAULT_EXEMPT_LIMIT = 20L;

    private final int avgWidthThreshold;
    private final long minRows;
    private final long exemptLimit;

    /** Creates the rule with default thresholds (avg_width &gt; 512B, reltuples &gt;= 1,000, LIMIT &gt; 20). */
    public ToastColumnInListQueryRule() {
        this(DEFAULT_AVG_WIDTH_BYTES, DEFAULT_MIN_ROWS, DEFAULT_EXEMPT_LIMIT);
    }

    /** Creates the rule with custom thresholds. */
    public ToastColumnInListQueryRule(int avgWidthThreshold, long minRows, long exemptLimit) {
        this.avgWidthThreshold = Math.max(64, avgWidthThreshold);
        this.minRows = Math.max(0L, minRows);
        this.exemptLimit = Math.max(0L, exemptLimit);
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
        return 280;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        if (schema == SchemaMetadata.EMPTY) {
            return RuleResult.pass();
        }
        for (StatementInfo stmt : context.info().statements()) {
            if (stmt.kind() != StatementKind.SELECT) {
                continue;
            }
            Long outerLimit = stmt.complexity().outerLimit();
            if (outerLimit != null && outerLimit <= exemptLimit) {
                continue;
            }
            for (QueryScopeInfo scope : stmt.scopes()) {
                if (scope.kind() != StatementKind.SELECT) {
                    continue;
                }
                // Check explicit projected columns first.
                for (ColumnRef ref : scope.projectedColumns()) {
                    Optional<TableMetadata> tmOpt = SqlOptimizerSupport.resolveTableMetadata(ref, scope, stmt, schema);
                    if (tmOpt.isEmpty()) {
                        continue;
                    }
                    TableMetadata tm = tmOpt.get();
                    if (isExemptTableLookup(tm, scope, stmt)) {
                        continue;
                    }
                    String col = ref.column().toLowerCase(Locale.ROOT);
                    ColumnMetadata cm = tm.columns().get(col);
                    if (cm != null && isWideToastColumn(cm)) {
                        return reportWideColumn(tm, cm);
                    }
                }
                // Also inspect SELECT * when projecting all columns of a large table with wide TOAST columns.
                if (scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_SELECT_STAR)) {
                    for (String tableName : scope.tables()) {
                        Optional<TableMetadata> tmOpt = schema.findTable(tableName);
                        if (tmOpt.isEmpty()) {
                            continue;
                        }
                        TableMetadata tm = tmOpt.get();
                        if (isExemptTableLookup(tm, scope, stmt)) {
                            continue;
                        }
                        for (ColumnMetadata cm : tm.columns().values()) {
                            if (isWideToastColumn(cm)) {
                                return reportWideColumn(tm, cm);
                            }
                        }
                    }
                }
            }
        }
        return RuleResult.pass();
    }

    private boolean isExemptTableLookup(TableMetadata tm, QueryScopeInfo scope, StatementInfo stmt) {
        long rows = tm.stats().estimatedRows();
        if (rows >= 0 && rows < minRows) {
            return true;
        }
        if (scope.conjunctiveEqualityColumns().isEmpty()) {
            return false;
        }
        // Single-row point lookup via PK / UNIQUE single-value equality ON THIS EXACT TABLE is exempt.
        Set<String> eqCols = null;
        for (ColumnRef eq : scope.conjunctiveEqualityColumns()) {
            if (scope.multiValueEqualityColumns().contains(eq)) {
                continue;
            }
            if (!SqlOptimizerSupport.belongsToTable(eq, tm.tableName(), scope, stmt)) {
                continue;
            }
            if (eqCols == null) {
                eqCols = new HashSet<>();
            }
            eqCols.add(eq.column().toLowerCase(Locale.ROOT));
        }
        return eqCols != null && tm.hasUniqueOrPrimaryKeyCoveredBy(eqCols);
    }

    private boolean isWideToastColumn(ColumnMetadata cm) {
        return cm.avgWidth() > avgWidthThreshold && SqlOptimizerSupport.isToastableType(cm.dataType());
    }

    private static RuleResult reportWideColumn(TableMetadata tm, ColumnMetadata cm) {
        String tbl = SqlOptimizerSupport.sanitize(tm.tableName());
        String col = SqlOptimizerSupport.sanitize(cm.name());
        return RuleResult.report(
                Severity.WARN,
                "Multi-row list query projects wide/TOASTed column '" + tbl + "." + col
                        + "' (" + SqlOptimizerSupport.sanitize(cm.dataType()) + ", avg_width=" + cm.avgWidth()
                        + "B), causing excessive TOAST decompression and network/memory overhead",
                "Project only required summary columns (Spring Data Interface Projection / DTO) "
                        + "or use a Deferred Join (Late Row Lookup) to fetch wide columns only for the final page");
    }
}
