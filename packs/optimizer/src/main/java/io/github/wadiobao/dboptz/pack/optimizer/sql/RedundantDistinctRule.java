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
import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Advises removing {@code SELECT DISTINCT} on a single base table when projected columns already
 * cover a {@code PRIMARY KEY} or guaranteed-unique ({@code NOT NULL} or PostgreSQL 15+
 * {@code UNIQUE NULLS NOT DISTINCT}) index, avoiding unnecessary {@code HashAggregate} /
 * {@code Unique Sort} work.
 *
 * <p>Never flags {@code DISTINCT ON (...)}, set-returning functions ({@code unnest}), or nullable
 * standard {@code UNIQUE NULLS DISTINCT} columns.
 *
 * @since 0.6.0
 */
public final class RedundantDistinctRule implements SqlRule {

    public static final String RULE_ID = "OPT_REDUNDANT_DISTINCT";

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
        return 285;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        if (schema == SchemaMetadata.EMPTY) {
            return RuleResult.pass();
        }
        for (StatementInfo stmt : context.info().statements()) {
            for (QueryScopeInfo scope : stmt.scopes()) {
                if (!scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_DISTINCT)
                        || scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_DISTINCT_ON)
                        || scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_SRF_IN_SELECT)
                        || scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_NON_TABLE_FROM)
                        || scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_GROUP_BY)
                        || scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_AGGREGATE_IN_SELECT)
                        || !scope.hasScopeFlag(QueryScopeInfo.SCOPE_SINGLE_BASE_TABLE)
                        || scope.tables().size() != 1) {
                    continue;
                }
                String tableName = scope.tables().iterator().next();
                Optional<TableMetadata> tmOpt = schema.findTable(tableName);
                if (tmOpt.isEmpty()) {
                    continue;
                }
                TableMetadata tm = tmOpt.get();
                Set<String> projected = new HashSet<>();
                if (scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_SELECT_STAR)) {
                    projected.addAll(tm.columnOrder());
                } else {
                    // Use bare top-level columns only so non-injective expressions like `(id % 2)`
                    // or `CASE WHEN id > 10 ...` never masquerade as projecting the unique key.
                    for (ColumnRef ref : scope.bareProjectedColumns()) {
                        projected.add(ref.column().toLowerCase(Locale.ROOT));
                    }
                }
                if (SqlOptimizerSupport.hasGuaranteedUniqueKeyCovered(tm, projected)) {
                    return RuleResult.report(
                            Severity.INFO,
                            "SELECT DISTINCT on '" + SqlOptimizerSupport.sanitize(tm.tableName())
                                    + "' is redundant because projected columns already cover a guaranteed-unique key",
                            "Remove DISTINCT to eliminate unnecessary Unique Sort / HashAggregate overhead");
                }
            }
        }
        return RuleResult.pass();
    }
}
