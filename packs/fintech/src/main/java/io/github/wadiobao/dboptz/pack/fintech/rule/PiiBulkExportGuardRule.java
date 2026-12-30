package io.github.wadiobao.dboptz.pack.fintech.rule;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.QueryComplexity;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementKind;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Prevents mass PII data exfiltration by blocking {@code SELECT}, DML {@code RETURNING}, and
 * {@code COPY ... TO} queries that return PII columns (matching configured patterns or
 * {@code @dboptz:pii}) unless the query is bounded by either:
 * <ol>
 *   <li>An outer static literal {@code LIMIT <= maxExportRows} on {@code SELECT}, or</li>
 *   <li>A single-table primary-key / non-partial non-expression unique-index point lookup verified
 *       via {@link SchemaMetadata}.</li>
 * </ol>
 *
 * <p>Fails closed on {@code SELECT *} / {@code TABLE <tbl>} / {@code COPY ... TO} when
 * {@link SchemaMetadata} is unavailable.
 *
 * @since 0.5.0
 */
public final class PiiBulkExportGuardRule implements SqlRule {

    public static final long DEFAULT_MAX_EXPORT_ROWS = 100L;

    private final PiiColumnAccessRule piiDetector;
    private final long maxExportRows;

    public PiiBulkExportGuardRule(Collection<String> piiPatterns, long maxExportRows) {
        if (maxExportRows <= 0) {
            throw new IllegalArgumentException("maxExportRows must be positive");
        }
        this.piiDetector = PiiColumnAccessRule.failClosedWildcardDetector(piiPatterns);
        this.maxExportRows = maxExportRows;
    }

    @Override
    public String id() {
        return "GUARD_PII_BULK_EXPORT";
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.GUARD;
    }

    @Override
    public int order() {
        return 46;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        for (StatementInfo stmt : context.info().statements()) {
            boolean isSelect = stmt.kind() == StatementKind.SELECT;
            if (!isSelect && !stmt.hasReturning()) {
                continue;
            }
            // O(1) fast-path: bounded SELECTs within maxExportRows skip PII column/schema scanning.
            if (isSelect) {
                QueryComplexity c = stmt.complexity();
                if (stmt.hasLimit() && !c.hasUnboundedOrDynamicLimit()
                        && c.outerLimit() != null && c.outerLimit() <= maxExportRows) {
                    continue;
                }
            }
            if (!(piiDetector.detectStatement(stmt, schema) instanceof RuleResult.Detected)) {
                continue;
            }
            if (isSingleTableUniquePointLookup(stmt, schema)) {
                continue;
            }
            return RuleResult.block(
                    "bulk PII export blocked: statement returning sensitive PII columns requires outer LIMIT <= "
                            + maxExportRows + " or a primary-key/unique point lookup",
                    "Append LIMIT " + maxExportRows + " or filter by a unique key (WHERE id = ?)");
        }
        return RuleResult.pass();
    }

    private static boolean isSingleTableUniquePointLookup(StatementInfo stmt, SchemaMetadata schema) {
        StatementKind kind = stmt.kind();
        boolean eligibleKind = kind == StatementKind.SELECT
                || (stmt.hasReturning() && (kind == StatementKind.UPDATE || kind == StatementKind.DELETE));
        if (!eligibleKind
                || schema == null || schema == SchemaMetadata.EMPTY
                || stmt.tables().size() != 1
                || stmt.complexity().setOperationCount() > 0
                || stmt.scopes().size() != 1) {
            return false;
        }
        QueryScopeInfo outerScope = stmt.scopes().get(0);
        if (outerScope.kind() != kind
                || outerScope.tableInstances().size() != 1
                || outerScope.conjunctiveEqualityColumns().isEmpty()) {
            return false;
        }
        String tableName = stmt.tables().iterator().next();
        Optional<TableMetadata> metaOpt = schema.findTable(tableName);
        if (metaOpt.isEmpty()) {
            return false;
        }
        TableMetadata tm = metaOpt.get();
        Set<String> singleValueEqCols = new HashSet<>(outerScope.conjunctiveEqualityColumns().size() * 2);
        for (ColumnRef eq : outerScope.conjunctiveEqualityColumns()) {
            if (!outerScope.multiValueEqualityColumns().contains(eq)) {
                singleValueEqCols.add(eq.column().toLowerCase(Locale.ROOT));
            }
        }
        // Rejects partial unique indexes (idx.partial()) and composite expression indexes (!idx.expressions().isEmpty()).
        return tm.hasUniqueOrPrimaryKeyCoveredBy(singleValueEqCols);
    }
}
