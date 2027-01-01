package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.JoinKeyPair;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Advises when a single query block joins two or more distinct one-to-many (non-unique FK) child
 * tables onto the same parent table, creating a multiplicative {@code N x M} Cartesian fan-out
 * (the classic Hibernate/JPA multi-{@code JOIN FETCH} {@code Set} explosion).
 *
 * <p>Skips 1:1 child joins whose foreign key columns carry a {@code UNIQUE} or {@code PRIMARY KEY}
 * constraint.
 *
 * @since 0.6.0
 */
public final class MultiOneToManyFanoutJoinRule implements SqlRule {

    public static final String RULE_ID = "OPT_MULTI_ONE_TO_MANY_FANOUT_JOIN";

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
        return 230;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        if (schema == SchemaMetadata.EMPTY) {
            return RuleResult.pass();
        }
        for (StatementInfo stmt : context.info().statements()) {
            for (QueryScopeInfo scope : stmt.scopes()) {
                if (scope.tableInstances().size() < 3 || scope.joinKeyPairs().size() < 2) {
                    continue;
                }
                Map<String, TableMetadata> metaByInstance = new HashMap<>();
                for (Map.Entry<String, String> entry : scope.tableInstances().entrySet()) {
                    Optional<TableMetadata> tm = schema.findTable(entry.getValue());
                    tm.ifPresent(tableMetadata -> metaByInstance.put(entry.getKey(), tableMetadata));
                }
                if (metaByInstance.size() < 3) {
                    continue;
                }

                // parentInstance -> distinct child instances joined via non-unique 1:N foreign keys
                Map<String, Set<String>> childrenByParent = new HashMap<>();
                for (JoinKeyPair pair : scope.joinKeyPairs()) {
                    String leftInst = resolveInstanceKey(pair.left().table(), scope);
                    String rightInst = resolveInstanceKey(pair.right().table(), scope);
                    if (leftInst == null || rightInst == null || leftInst.equals(rightInst)) {
                        continue;
                    }
                    TableMetadata leftTm = metaByInstance.get(leftInst);
                    TableMetadata rightTm = metaByInstance.get(rightInst);
                    if (leftTm == null || rightTm == null) {
                        continue;
                    }
                    if (SqlOptimizerSupport.isNonUniqueForeignKeyToParent(
                            leftTm, pair.left().column(), rightTm, pair.right().column())) {
                        childrenByParent.computeIfAbsent(rightInst, k -> new LinkedHashSet<>()).add(leftInst);
                    } else if (SqlOptimizerSupport.isNonUniqueForeignKeyToParent(
                            rightTm, pair.right().column(), leftTm, pair.left().column())) {
                        childrenByParent.computeIfAbsent(leftInst, k -> new LinkedHashSet<>()).add(rightInst);
                    }
                }

                for (Map.Entry<String, Set<String>> entry : childrenByParent.entrySet()) {
                    if (entry.getValue().size() >= 2) {
                        String parentName = SqlOptimizerSupport.sanitize(metaByInstance.get(entry.getKey()).tableName());
                        Set<String> childNames = new LinkedHashSet<>();
                        for (String childInst : entry.getValue()) {
                            childNames.add(SqlOptimizerSupport.sanitize(metaByInstance.get(childInst).tableName()));
                        }
                        return RuleResult.report(
                                Severity.WARN,
                                "Query joins " + entry.getValue().size()
                                        + " one-to-many child tables (" + String.join(", ", childNames)
                                        + ") onto parent '" + parentName
                                        + "', causing multiplicative N x M row fan-out",
                                "Split into separate queries (Hibernate @BatchSize or WHERE parent_id = ANY(?)) "
                                        + "or pre-aggregate each child in a LATERAL subquery");
                    }
                }
            }
        }
        return RuleResult.pass();
    }

    private static String resolveInstanceKey(String qualifier, QueryScopeInfo scope) {
        if (qualifier == null || qualifier.isBlank()) {
            return null;
        }
        String lower = qualifier.toLowerCase(Locale.ROOT);
        if (scope.tableInstances().containsKey(lower)) {
            return lower;
        }
        String stripped = SqlOptimizerSupport.stripSchema(lower);
        if (scope.tableInstances().containsKey(stripped)) {
            return stripped;
        }
        return null;
    }
}
