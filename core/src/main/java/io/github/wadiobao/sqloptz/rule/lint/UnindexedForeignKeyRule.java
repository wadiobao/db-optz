package io.github.wadiobao.sqloptz.rule.lint;

import io.github.wadiobao.sqloptz.api.RuleCategory;
import io.github.wadiobao.sqloptz.api.RuleContext;
import io.github.wadiobao.sqloptz.api.RuleResult;
import io.github.wadiobao.sqloptz.api.Severity;
import io.github.wadiobao.sqloptz.api.SqlRule;
import io.github.wadiobao.sqloptz.api.StatementInfo;
import io.github.wadiobao.sqloptz.api.StatementKind;
import io.github.wadiobao.sqloptz.api.metadata.ForeignKeyMetadata;
import io.github.wadiobao.sqloptz.api.metadata.SchemaMetadata;
import io.github.wadiobao.sqloptz.api.metadata.TableMetadata;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Advises when a query joins on or deletes/updates a parent row referenced by an unindexed
 * PostgreSQL foreign key.
 *
 * <p>Unlike primary keys, PostgreSQL does not automatically create indexes on foreign-key columns,
 * causing parent {@code DELETE}/{@code UPDATE} statements and child-to-parent {@code JOIN}s to
 * perform full sequential scans on child tables.
 *
 * @since 0.3.0
 */
public final class UnindexedForeignKeyRule implements SqlRule {

    @Override
    public String id() {
        return "LINT_UNINDEXED_FOREIGN_KEY";
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.LINT;
    }

    @Override
    public int order() {
        return 138;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        if (schema == SchemaMetadata.EMPTY) {
            return RuleResult.pass();
        }
        for (StatementInfo stmt : context.info().statements()) {
            // 1. Parent DELETE or UPDATE -> check incoming FKs on child tables
            if (stmt.kind() == StatementKind.DELETE || stmt.kind() == StatementKind.UPDATE) {
                for (String modified : stmt.modifiedTables()) {
                    Optional<TableMetadata> parentOpt = schema.findTable(modified);
                    if (parentOpt.isEmpty()) {
                        continue;
                    }
                    for (ForeignKeyMetadata fk : parentOpt.get().incomingForeignKeys()) {
                        if (!fk.indexedOnChild() && !fk.childColumns().isEmpty()) {
                            String cols = String.join(", ", fk.childColumns());
                            return RuleResult.report(
                                    Severity.WARN,
                                    "Unindexed foreign key '" + fk.constraintName() + "' on child table '"
                                            + fk.childTable() + "(" + cols + ")' referencing '"
                                            + fk.referencedTable() + "' will trigger sequential scans on DELETE/UPDATE",
                                    "CREATE INDEX CONCURRENTLY idx_" + fk.childTable() + "_"
                                            + String.join("_", fk.childColumns())
                                            + " ON " + fk.childTable() + " (" + cols + ")");
                        }
                    }
                }
            }

            // 2. Multi-table SELECT (JOIN) -> check outgoing FKs between joined tables
            if (stmt.kind() == StatementKind.SELECT && stmt.tables().size() >= 2) {
                Set<String> queriedNorm = null;
                for (String table : stmt.tables()) {
                    Optional<TableMetadata> metaOpt = schema.findTable(table);
                    if (metaOpt.isEmpty() || metaOpt.get().outgoingForeignKeys().isEmpty()) {
                        continue;
                    }
                    for (ForeignKeyMetadata fk : metaOpt.get().outgoingForeignKeys()) {
                        if (fk.indexedOnChild() || fk.childColumns().isEmpty()) {
                            continue;
                        }
                        if (queriedNorm == null) {
                            queriedNorm = new java.util.HashSet<>(stmt.tables().size());
                            for (String t : stmt.tables()) {
                                queriedNorm.add(stripSchema(t).toLowerCase(Locale.ROOT));
                            }
                        }
                        if (queriedNorm.contains(fk.referencedTable())) {
                            String cols = String.join(", ", fk.childColumns());
                            return RuleResult.report(
                                    Severity.WARN,
                                    "JOIN uses unindexed foreign key '" + fk.constraintName() + "' on '"
                                            + fk.childTable() + "(" + cols + ")' referencing '"
                                            + fk.referencedTable() + "'",
                                    "CREATE INDEX CONCURRENTLY idx_" + fk.childTable() + "_"
                                            + String.join("_", fk.childColumns())
                                            + " ON " + fk.childTable() + " (" + cols + ")");
                        }
                    }
                }
            }
        }
        return RuleResult.pass();
    }

    private static String stripSchema(String table) {
        int dot = table.lastIndexOf('.');
        return dot >= 0 && dot < table.length() - 1 ? table.substring(dot + 1) : table;
    }
}
