package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.BoundColumnValues;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Advises creating a PostgreSQL partial index ({@code CREATE INDEX ... WHERE <col> = <value>})
 * when a query filters a large table ({@code reltuples >= 50,000}) with a constant literal equality
 * whose {@code pg_stats} MCV frequency is below {@code 5%} (skewed low-frequency states such as
 * {@code status = 'PENDING'} or {@code processed = false}) and the table has no partial index yet.
 *
 * <p>Uses only SHA-256 hashes of canonical literals ({@link BoundColumnValues#literalHashes()})
 * cross-referenced against {@link ColumnMetadata#mostCommonValueFrequencyForHash(String)} so raw
 * SQL literals are never retained or emitted in findings.
 *
 * @since 0.6.0
 */
public final class PartialIndexCandidateRule implements SqlRule {

    public static final String RULE_ID = "OPT_PARTIAL_INDEX_CANDIDATE";
    public static final long DEFAULT_MIN_ROWS = 50_000L;
    public static final double DEFAULT_MAX_SELECTIVITY = 0.05d;

    private final long minRows;
    private final double maxSelectivity;

    /** Creates the rule with default thresholds (50,000 rows, &lt; 5% MCV frequency). */
    public PartialIndexCandidateRule() {
        this(DEFAULT_MIN_ROWS, DEFAULT_MAX_SELECTIVITY);
    }

    /** Creates the rule with custom table-row and selectivity thresholds. */
    public PartialIndexCandidateRule(long minRows, double maxSelectivity) {
        this.minRows = Math.max(1L, minRows);
        this.maxSelectivity = maxSelectivity > 0.0d && maxSelectivity < 1.0d
                ? maxSelectivity : DEFAULT_MAX_SELECTIVITY;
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
        return 220;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        if (schema == SchemaMetadata.EMPTY) {
            return RuleResult.pass();
        }
        for (StatementInfo stmt : context.info().statements()) {
            for (QueryScopeInfo scope : stmt.scopes()) {
                if (scope.conjunctiveBoundValues().isEmpty()) {
                    continue;
                }
                for (Map.Entry<ColumnRef, BoundColumnValues> entry : scope.conjunctiveBoundValues().entrySet()) {
                    BoundColumnValues bcv = entry.getValue();
                    ColumnRef ref = entry.getKey();
                    // Only evaluate single-value explicit literal equality (never '?' or multi-value IN).
                    if (bcv == null
                            || bcv.literalHashes().size() != 1
                            || !bcv.paramIndexes().isEmpty()
                            || scope.multiValueEqualityColumns().contains(ref)) {
                        continue;
                    }
                    Optional<TableMetadata> tmOpt = SqlOptimizerSupport.resolveTableMetadata(ref, scope, stmt, schema);
                    if (tmOpt.isEmpty()) {
                        continue;
                    }
                    TableMetadata tm = tmOpt.get();
                    if (tm.stats().estimatedRows() < minRows) {
                        continue;
                    }
                    String col = ref.column().toLowerCase(Locale.ROOT);
                    // Skip unique/PK columns (every individual value is naturally rare).
                    if (tm.hasUniqueOrPrimaryKeyCoveredBy(Set.of(col))) {
                        continue;
                    }
                    if (hasPartialIndex(tm)) {
                        continue;
                    }
                    ColumnMetadata cm = tm.columns().get(col);
                    if (cm == null) {
                        continue;
                    }
                    for (String hash : bcv.literalHashes()) {
                        Double freq = cm.mostCommonValueFrequencyForHash(hash);
                        if (freq != null && freq > 0.0d && freq < maxSelectivity) {
                            int pctTenths = (int) Math.round(freq * 1000.0d);
                            String pctText = (pctTenths / 10) + "." + (pctTenths % 10) + "%";
                            String safeTbl = SqlOptimizerSupport.sanitize(tm.tableName());
                            String safeCol = SqlOptimizerSupport.sanitize(col);
                            return RuleResult.report(
                                    Severity.INFO,
                                    "Constant equality filter on '" + safeTbl + "." + safeCol
                                            + "' matches only ~" + pctText + " of ~" + tm.stats().estimatedRows()
                                            + " rows (strong partial index candidate)",
                                    "Consider a partial index on " + safeTbl
                                            + " filtered by this rare state: CREATE INDEX CONCURRENTLY ON "
                                            + safeTbl + " (<lookup_or_sort_cols>) WHERE " + safeCol + " = <value>");
                        }
                    }
                }
            }
        }
        return RuleResult.pass();
    }

    private static boolean hasPartialIndex(TableMetadata table) {
        for (IndexMetadata idx : table.indexes()) {
            if (idx.partial()) {
                return true;
            }
        }
        return false;
    }
}
