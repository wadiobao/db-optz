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
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.util.Collection;
import java.util.Optional;

/**
 * Prevents mass PII data exfiltration by blocking {@code SELECT} queries that return PII columns
 * (matching configured patterns or {@code @dboptz:pii}) unless the query is bounded by either:
 * <ol>
 *   <li>An outer static literal {@code LIMIT <= maxExportRows}, or</li>
 *   <li>A primary-key / unique-index point lookup verified via {@link SchemaMetadata}.</li>
 * </ol>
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
        this.piiDetector = PiiColumnAccessRule.advisory(piiPatterns, true);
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
        for (StatementInfo stmt : context.info().statements()) {
            if (stmt.kind() != StatementKind.SELECT) {
                continue;
            }
            if (!(piiDetector.detect(context) instanceof RuleResult.Detected)) {
                continue;
            }
            QueryComplexity c = stmt.complexity();
            if (stmt.hasLimit() && !c.hasUnboundedOrDynamicLimit()
                    && c.outerLimit() != null && c.outerLimit() <= maxExportRows) {
                continue;
            }
            if (isSingleTableUniquePointLookup(stmt, context.schemaMetadata())) {
                continue;
            }
            return RuleResult.block(
                    "bulk PII export blocked: SELECT reading sensitive PII columns requires outer LIMIT <= "
                            + maxExportRows + " or a primary-key/unique point lookup",
                    "Append LIMIT " + maxExportRows + " or filter by a unique key (WHERE id = ?)");
        }
        return RuleResult.pass();
    }

    private static boolean isSingleTableUniquePointLookup(StatementInfo stmt, SchemaMetadata schema) {
        if (schema == null || schema == SchemaMetadata.EMPTY
                || stmt.tables().size() != 1
                || stmt.complexity().setOperationCount() > 0) {
            return false;
        }
        String tableName = stmt.tables().iterator().next();
        Optional<TableMetadata> metaOpt = schema.findTable(tableName);
        if (metaOpt.isEmpty()) {
            return false;
        }
        TableMetadata tm = metaOpt.get();
        QueryScopeInfo outerScope = null;
        int selectScopeCount = 0;
        for (QueryScopeInfo s : stmt.scopes()) {
            if (s.kind() == StatementKind.SELECT) {
                selectScopeCount++;
                outerScope = s;
            }
        }
        if (selectScopeCount != 1
                || outerScope == null
                || outerScope.tableInstances().size() != 1
                || outerScope.conjunctiveEqualityColumns().isEmpty()) {
            return false;
        }
        for (IndexMetadata idx : tm.indexes()) {
            if ((!idx.primaryKey() && !idx.unique()) || idx.columns().isEmpty()) {
                continue;
            }
            boolean allCovered = true;
            for (String idxCol : idx.columns()) {
                boolean matched = false;
                for (ColumnRef eq : outerScope.conjunctiveEqualityColumns()) {
                    if (eq.column().equalsIgnoreCase(idxCol)
                            && !outerScope.multiValueEqualityColumns().contains(eq)) {
                        matched = true;
                        break;
                    }
                }
                if (!matched) {
                    allCovered = false;
                    break;
                }
            }
            if (allCovered) {
                return true;
            }
        }
        return false;
    }
}
