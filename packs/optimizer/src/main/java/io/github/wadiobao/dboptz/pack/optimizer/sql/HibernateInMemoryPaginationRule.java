package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.JoinKeyPair;
import io.github.wadiobao.dboptz.sql.api.LeftJoinInfo;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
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
 * Detects the classic Hibernate/JPA {@code HHH90003004} in-memory pagination anti-pattern:
 * a {@code SELECT} performing a {@code LEFT JOIN} onto a 1:N child collection table (non-unique
 * foreign key), projecting columns from both parent and child tables, specifying {@code ORDER BY},
 * yet omitting SQL {@code LIMIT} / {@code FETCH} on a non-trivial parent table ({@code reltuples >= 5,000})
 * because Hibernate stripped {@code LIMIT} and fell back to loading the entire result set into JVM RAM.
 *
 * @since 0.6.0
 */
public final class HibernateInMemoryPaginationRule implements SqlRule {

    public static final String RULE_ID = "LINT_HIBERNATE_IN_MEMORY_PAGINATION";
    public static final long DEFAULT_MIN_PARENT_ROWS = 5_000L;

    private final long minParentRows;

    /** Creates the rule with default parent-table row threshold ({@value #DEFAULT_MIN_PARENT_ROWS}). */
    public HibernateInMemoryPaginationRule() {
        this(DEFAULT_MIN_PARENT_ROWS);
    }

    /** Creates the rule with a custom parent-table row threshold. */
    public HibernateInMemoryPaginationRule(long minParentRows) {
        this.minParentRows = Math.max(0L, minParentRows);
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
        return 290;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        if (schema == SchemaMetadata.EMPTY) {
            return RuleResult.pass();
        }
        for (StatementInfo stmt : context.info().statements()) {
            if (stmt.kind() != StatementKind.SELECT || stmt.hasLimit()) {
                continue;
            }
            for (QueryScopeInfo scope : stmt.scopes()) {
                if (scope.kind() != StatementKind.SELECT
                        || scope.leftJoins().isEmpty()
                        || scope.orderByItems().isEmpty()
                        || scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_LIMIT)) {
                    continue;
                }
                Map<String, TableMetadata> metaByInstance = new HashMap<>();
                for (Map.Entry<String, String> entry : scope.tableInstances().entrySet()) {
                    Optional<TableMetadata> tm = schema.findTable(entry.getValue());
                    tm.ifPresent(tableMetadata -> metaByInstance.put(entry.getKey(), tableMetadata));
                }

                for (LeftJoinInfo lj : scope.leftJoins()) {
                    TableMetadata childTm = metaByInstance.get(lj.rightInstanceKey());
                    if (childTm == null) {
                        continue;
                    }
                    for (JoinKeyPair pair : lj.onKeyPairs()) {
                        String leftInst = resolveInstance(pair.left().table(), scope);
                        String rightInst = resolveInstance(pair.right().table(), scope);
                        if (leftInst == null || rightInst == null || leftInst.equals(rightInst)) {
                            continue;
                        }
                        String parentInst;
                        String childCol;
                        String parentCol;
                        if (rightInst.equals(lj.rightInstanceKey())) {
                            parentInst = leftInst;
                            childCol = pair.right().column();
                            parentCol = pair.left().column();
                        } else if (leftInst.equals(lj.rightInstanceKey())) {
                            parentInst = rightInst;
                            childCol = pair.left().column();
                            parentCol = pair.right().column();
                        } else {
                            continue;
                        }
                        TableMetadata parentTm = metaByInstance.get(parentInst);
                        if (parentTm == null) {
                            continue;
                        }
                        long parentRows = parentTm.stats().estimatedRows();
                        if (parentRows >= 0 && parentRows < minParentRows) {
                            continue;
                        }
                        if (!SqlOptimizerSupport.isNonUniqueForeignKeyToParent(childTm, childCol, parentTm, parentCol)) {
                            continue;
                        }
                        // Exempt single-parent detail fetches (e.g. WHERE parent.id = ? with LEFT JOIN FETCH + @OrderBy).
                        if (isPinnedToSingleParentRow(scope, parentInst, parentTm)) {
                            continue;
                        }
                        boolean projectsBoth = scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_SELECT_STAR)
                                || (projectsInstance(scope, parentInst, parentTm.tableName())
                                        && projectsInstance(scope, lj.rightInstanceKey(), childTm.tableName()));
                        if (projectsBoth) {
                            return RuleResult.report(
                                    Severity.WARN,
                                    "Unbounded ORDER BY SELECT with 1:N LEFT JOIN ('"
                                            + SqlOptimizerSupport.sanitize(parentTm.tableName())
                                            + "' -> '" + SqlOptimizerSupport.sanitize(childTm.tableName())
                                            + "') projects both tables without SQL LIMIT (Hibernate HHH90003004 "
                                            + "in-memory pagination OOM risk)",
                                    "Split pagination into two steps: (1) paginate parent IDs with SQL LIMIT/OFFSET "
                                            + "or Keyset, then (2) hydrate children with WHERE parent_id = ANY(?) or @BatchSize");
                        }
                    }
                }
            }
        }
        return RuleResult.pass();
    }

    private static boolean isPinnedToSingleParentRow(
            QueryScopeInfo scope, String parentInst, TableMetadata parentTm) {
        if (scope.conjunctiveEqualityColumns().isEmpty()) {
            return false;
        }
        Set<String> singleValCols = new HashSet<>();
        for (ColumnRef ref : scope.conjunctiveEqualityColumns()) {
            if (scope.multiValueEqualityColumns().contains(ref)) {
                continue;
            }
            if (SqlOptimizerSupport.matchesInstance(ref, parentInst, parentTm.tableName(), scope.tableInstances())) {
                singleValCols.add(ref.column().toLowerCase(Locale.ROOT));
            }
        }
        return !singleValCols.isEmpty() && parentTm.hasUniqueOrPrimaryKeyCoveredBy(singleValCols);
    }

    private static boolean projectsInstance(QueryScopeInfo scope, String instanceKey, String baseTable) {
        for (ColumnRef ref : scope.projectedColumns()) {
            if (SqlOptimizerSupport.matchesInstance(ref, instanceKey, baseTable, scope.tableInstances())) {
                return true;
            }
        }
        return false;
    }

    private static String resolveInstance(String qualifier, QueryScopeInfo scope) {
        if (qualifier == null || qualifier.isBlank()) {
            return null;
        }
        String lower = qualifier.toLowerCase(Locale.ROOT);
        if (scope.tableInstances().containsKey(lower)) {
            return lower;
        }
        String stripped = SqlOptimizerSupport.stripSchema(lower);
        return scope.tableInstances().containsKey(stripped) ? stripped : null;
    }
}
