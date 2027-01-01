package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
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
import java.util.Optional;

/**
 * Advises when a case-insensitive {@code ILIKE} or {@code ~*} predicate filters a column on a
 * non-trivial table without a PostgreSQL trigram ({@code gin_trgm_ops}/{@code gist_trgm_ops}),
 * {@code lower(col)} expression index, or {@code citext} B-tree index.
 *
 * <p>Catches prefix {@code ILIKE 'abc%'} predicates that bypass leading-wildcard checks yet still
 * cannot use a plain PostgreSQL B-tree index.
 *
 * @since 0.6.0
 */
public final class IlikeWithoutTrigramRule implements SqlRule {

    public static final String RULE_ID = "OPT_ILIKE_WITHOUT_TRIGRAM";
    public static final long DEFAULT_MIN_ROWS = 10_000L;

    private final long minRows;

    /** Creates the rule with default table-size threshold ({@value #DEFAULT_MIN_ROWS} rows). */
    public IlikeWithoutTrigramRule() {
        this(DEFAULT_MIN_ROWS);
    }

    /** Creates the rule with a custom minimum table row threshold when statistics are available. */
    public IlikeWithoutTrigramRule(long minRows) {
        this.minRows = Math.max(0L, minRows);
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
        return 215;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        for (StatementInfo stmt : context.info().statements()) {
            if (!stmt.hasOptimizerFlag(StatementInfo.FLAG_ILIKE_OR_IREGEX) || stmt.ilikeColumns().isEmpty()) {
                continue;
            }
            QueryScopeInfo outerScope = stmt.scopes().isEmpty() ? null : stmt.scopes().get(stmt.scopes().size() - 1);
            for (ColumnRef ref : stmt.ilikeColumns()) {
                String col = ref.column().toLowerCase(Locale.ROOT);
                Optional<TableMetadata> tmOpt = SqlOptimizerSupport.resolveTableMetadata(ref, outerScope, stmt, schema);
                if (tmOpt.isPresent()) {
                    TableMetadata tm = tmOpt.get();
                    long rows = tm.stats().estimatedRows();
                    if (rows >= 0 && rows < minRows) {
                        continue;
                    }
                    if (hasCaseInsensitiveIndex(tm, col)) {
                        continue;
                    }
                    String safeTbl = SqlOptimizerSupport.sanitize(tm.tableName());
                    String safeCol = SqlOptimizerSupport.sanitize(col);
                    return RuleResult.report(
                            Severity.WARN,
                            "Case-insensitive ILIKE / ~* predicate on '" + safeTbl + "." + safeCol
                                    + "' cannot use a standard B-tree index and lacks a pg_trgm or lower() index",
                            "Create a trigram index: CREATE INDEX CONCURRENTLY ON " + safeTbl
                                    + " USING gin (" + safeCol + " gin_trgm_ops) — or (lower(" + safeCol
                                    + ") text_pattern_ops) for prefix matching");
                }
                if (schema == SchemaMetadata.EMPTY) {
                    String safeCol = SqlOptimizerSupport.sanitize(col);
                    String qual = ref.table() != null
                            ? SqlOptimizerSupport.sanitize(ref.table()) + "." + safeCol : safeCol;
                    return RuleResult.report(
                            Severity.WARN,
                            "Case-insensitive ILIKE / ~* predicate on '" + qual
                                    + "' cannot use a standard PostgreSQL B-tree index",
                            "Create a pg_trgm GIN/GiST index (USING gin (" + safeCol
                                    + " gin_trgm_ops)) or filter with LOWER(" + safeCol + ") backed by a functional index");
                }
            }
        }
        return RuleResult.pass();
    }

    private static boolean hasCaseInsensitiveIndex(TableMetadata table, String col) {
        // NOTE: PostgreSQL CANNOT use an expression index `(lower(col))` to satisfy `col ILIKE ...`
        // unless the query itself is rewritten to `lower(col) LIKE ...`; only pg_trgm on `col`
        // or a `citext` B-tree leading index satisfies `col ILIKE` / `col ~*` directly.
        ColumnMetadata cm = table.columns().get(col);
        boolean isCitext = cm != null && "citext".equalsIgnoreCase(cm.dataType().trim());
        for (IndexMetadata idx : table.indexes()) {
            if (!idx.columns().contains(col)) {
                continue;
            }
            if (idx.hasOperatorClassForColumn(col, "gin_trgm_ops")
                    || idx.hasOperatorClassForColumn(col, "gist_trgm_ops")) {
                return true;
            }
            if (isCitext && idx.isBtreeLeadingColumn(col)) {
                return true;
            }
        }
        return false;
    }
}
