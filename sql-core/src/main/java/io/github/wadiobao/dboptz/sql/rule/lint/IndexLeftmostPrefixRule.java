package io.github.wadiobao.dboptz.sql.rule.lint;

import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Advises when a {@code WHERE} or {@code JOIN ON} predicate filters on a non-leading column of a
 * composite PostgreSQL B-tree index while omitting its leading column(s), and no other B-tree
 * index leads with the filtered column.
 *
 * @since 0.3.0
 */
public final class IndexLeftmostPrefixRule implements SqlRule {

    @Override
    public String id() {
        return "LINT_INDEX_LEFTMOST_PREFIX";
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.LINT;
    }

    @Override
    public int order() {
        return 136;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        SchemaMetadata schema = context.schemaMetadata();
        if (schema == SchemaMetadata.EMPTY) {
            return RuleResult.pass();
        }
        for (StatementInfo stmt : context.info().statements()) {
            if (stmt.filterColumns().isEmpty()) {
                continue;
            }
            String singleTable = stmt.tables().size() == 1 ? stmt.tables().iterator().next() : null;
            Map<String, Set<String>> filteredByTable = new HashMap<>();
            for (ColumnRef ref : stmt.filterColumns()) {
                String table = ref.table() != null ? ref.table() : singleTable;
                if (table != null) {
                    filteredByTable
                            .computeIfAbsent(table, k -> new HashSet<>())
                            .add(ref.column().toLowerCase(Locale.ROOT));
                }
            }
            for (Map.Entry<String, Set<String>> entry : filteredByTable.entrySet()) {
                Optional<TableMetadata> metaOpt = schema.findTable(entry.getKey());
                if (metaOpt.isEmpty()) {
                    continue;
                }
                TableMetadata tableMeta = metaOpt.get();
                Set<String> filteredCols = entry.getValue();
                for (String col : filteredCols) {
                    // Already covered as the leftmost column of some B-tree index -> optimal
                    if (tableMeta.hasBtreeLeadingIndex(col)) {
                        continue;
                    }
                    for (IndexMetadata idx : tableMeta.indexes()) {
                        if (!"btree".equals(idx.accessMethod()) || idx.columns().size() < 2) {
                            continue;
                        }
                        int pos = idx.columns().indexOf(col);
                        if (pos > 0 && !filteredCols.contains(idx.columns().get(0))) {
                            String leading = idx.columns().get(0);
                            return RuleResult.report(
                                    Severity.WARN,
                                    "Predicate on '" + tableMeta.tableName() + "." + col
                                            + "' skips leading column '" + leading
                                            + "' of composite B-tree index '" + idx.name() + "'",
                                    "Include '" + leading + "' in the WHERE predicate or create an index starting with ("
                                            + col + ")");
                        }
                    }
                }
            }
        }
        return RuleResult.pass();
    }
}
