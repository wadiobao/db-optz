package io.github.wadiobao.dboptz.sql.rule.lint;

import io.github.wadiobao.dboptz.sql.api.ColumnComparisonRef;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementKind;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Advises against unbounded {@code SELECT} queries (no {@code LIMIT}/{@code FETCH} and no
 * aggregate/{@code GROUP BY}) targeting large tables according to PostgreSQL {@code reltuples}
 * estimates, while exempting single-row point lookups constrained by a {@code PRIMARY KEY} or
 * {@code UNIQUE} index.
 *
 * @since 0.3.0
 */
public final class UnboundedSelectRule implements SqlRule {

    /** Default minimum estimated table row count before flagging an unbounded SELECT. */
    public static final long DEFAULT_MIN_ESTIMATED_ROWS = 100_000L;

    private final long minEstimatedRows;

    /** Creates a rule using {@link #DEFAULT_MIN_ESTIMATED_ROWS}. */
    public UnboundedSelectRule() {
        this(DEFAULT_MIN_ESTIMATED_ROWS);
    }

    /**
     * Creates a rule flagging unbounded {@code SELECT} statements on tables whose estimated row
     * count is at least {@code minEstimatedRows}.
     *
     * @param minEstimatedRows minimum estimated rows; must be {@code >= 1}
     */
    public UnboundedSelectRule(long minEstimatedRows) {
        if (minEstimatedRows < 1) {
            throw new IllegalArgumentException("minEstimatedRows must be >= 1");
        }
        this.minEstimatedRows = minEstimatedRows;
    }

    /** Returns the configured estimated row threshold. */
    public long minEstimatedRows() {
        return minEstimatedRows;
    }

    @Override
    public String id() {
        return "LINT_UNBOUNDED_SELECT";
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.LINT;
    }

    @Override
    public int order() {
        return 137;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        if (schema == SchemaMetadata.EMPTY) {
            return RuleResult.pass();
        }
        for (StatementInfo stmt : context.info().statements()) {
            if (stmt.kind() != StatementKind.SELECT || stmt.hasLimit() || stmt.hasAggregateOrGroupBy()) {
                continue;
            }
            String singleTable = stmt.tables().size() == 1 ? stmt.tables().iterator().next() : null;
            Map<String, Set<String>> eqColsByTable = null;

            for (String table : stmt.tables()) {
                Optional<TableMetadata> metaOpt = schema.findTable(table);
                if (metaOpt.isEmpty()) {
                    continue;
                }
                TableMetadata meta = metaOpt.get();
                long estRows = meta.stats().bestRowEstimate();
                if (estRows < minEstimatedRows) {
                    continue;
                }
                // Build equality column map lazily only when a large table is actually hit
                if (eqColsByTable == null) {
                    eqColsByTable = collectEqualityColumns(stmt, singleTable);
                }
                Set<String> eqCols = eqColsByTable.getOrDefault(table.toLowerCase(Locale.ROOT), Set.of());
                if (eqCols.isEmpty()) {
                    eqCols = eqColsByTable.getOrDefault(meta.tableName(), Set.of());
                }
                // Point lookup by PRIMARY KEY or UNIQUE index returns at most 1 row -> safe
                if (meta.hasUniqueOrPrimaryKeyCoveredBy(eqCols)) {
                    continue;
                }
                return RuleResult.report(
                        Severity.WARN,
                        "Unbounded SELECT without LIMIT on large table '" + meta.tableName()
                                + "' (estimated ~" + estRows + " rows)",
                        "Add a LIMIT clause or keyset pagination to prevent JVM heap exhaustion");
            }
        }
        return RuleResult.pass();
    }

    private static Map<String, Set<String>> collectEqualityColumns(StatementInfo stmt, String singleTable) {
        if (stmt.columnComparisons().isEmpty()) {
            return Map.of();
        }
        Map<String, Set<String>> map = new HashMap<>(4);
        for (ColumnComparisonRef cmp : stmt.columnComparisons()) {
            if (!cmp.equality()) {
                continue;
            }
            String table = cmp.table() != null ? cmp.table() : singleTable;
            if (table != null) {
                map.computeIfAbsent(table.toLowerCase(Locale.ROOT), k -> new HashSet<>(4))
                        .add(cmp.column().toLowerCase(Locale.ROOT));
            }
        }
        return map;
    }
}
