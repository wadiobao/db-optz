package io.github.wadiobao.dboptz.pack.optimizer.sql;

import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.OrderByItem;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.ForeignKeyMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Shared metadata resolution and safety-guardrail helpers for SQL optimizer advisory rules.
 */
final class SqlOptimizerSupport {

    private SqlOptimizerSupport() {
    }

    /**
     * Resolves a column qualifier (alias or base table name) to a concrete base table name within
     * {@code scope} or {@code stmt}.
     */
    static String resolveBaseTable(String qualifier, QueryScopeInfo scope, StatementInfo stmt) {
        if (qualifier != null && !qualifier.isBlank()) {
            String lower = qualifier.toLowerCase(Locale.ROOT);
            if (scope != null && !scope.tableInstances().isEmpty()) {
                String mapped = scope.tableInstances().get(lower);
                if (mapped != null) {
                    return mapped;
                }
            }
            return qualifier;
        }
        if (scope != null && scope.tables().size() == 1) {
            return scope.tables().iterator().next();
        }
        if (stmt != null && stmt.tables().size() == 1) {
            return stmt.tables().iterator().next();
        }
        return null;
    }

    /**
     * Resolves a {@link ColumnRef} to its {@link TableMetadata} if unambiguous and present in
     * {@code schema}.
     */
    static Optional<TableMetadata> resolveTableMetadata(
            ColumnRef ref, QueryScopeInfo scope, StatementInfo stmt, SchemaMetadata schema) {
        if (ref == null || schema == null || schema == SchemaMetadata.EMPTY) {
            return Optional.empty();
        }
        String table = resolveBaseTable(ref.table(), scope, stmt);
        if (table != null) {
            return schema.findTable(table);
        }
        // Fallback: if unqualified in a multi-table scope, locate the unique table owning the column.
        if (scope != null && !scope.tables().isEmpty()) {
            String col = ref.column().toLowerCase(Locale.ROOT);
            TableMetadata found = null;
            for (String candidate : scope.tables()) {
                Optional<TableMetadata> tm = schema.findTable(candidate);
                if (tm.isPresent() && tm.get().columns().containsKey(col)) {
                    if (found != null) {
                        return Optional.empty();
                    }
                    found = tm.get();
                }
            }
            return Optional.ofNullable(found);
        }
        return Optional.empty();
    }

    /**
     * Checks whether {@code table} has a full non-partial, non-expression {@code PRIMARY KEY} or
     * {@code UNIQUE} index covering {@code cols} that cannot admit duplicate {@code NULL} tuples
     * (either PostgreSQL 15+ {@code UNIQUE NULLS NOT DISTINCT} or every key column is {@code NOT NULL}).
     */
    static boolean hasGuaranteedUniqueKeyCovered(TableMetadata table, Set<String> cols) {
        if (table == null || cols == null || cols.isEmpty()) {
            return false;
        }
        for (IndexMetadata idx : table.indexes()) {
            if (!(idx.primaryKey() || idx.unique())
                    || idx.partial()
                    || !idx.expressions().isEmpty()
                    || idx.columns().isEmpty()) {
                continue;
            }
            if (!cols.containsAll(idx.columns())) {
                continue;
            }
            if (idx.primaryKey() || idx.nullsNotDistinct()) {
                return true;
            }
            boolean allNotNull = true;
            for (String colName : idx.columns()) {
                ColumnMetadata cm = table.columns().get(colName);
                if (cm == null || cm.nullable()) {
                    allNotNull = false;
                    break;
                }
            }
            if (allNotNull) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns {@code true} if {@code childTable} has an outgoing foreign key on {@code childCol}
     * referencing {@code parentTable.parentCol} whose child FK columns are NOT unique on
     * {@code childTable} (i.e. a genuine 1:N child relationship capable of row fan-out).
     */
    static boolean isNonUniqueForeignKeyToParent(
            TableMetadata childTable,
            String childCol,
            TableMetadata parentTable,
            String parentCol) {
        if (childTable == null || parentTable == null || childCol == null || parentCol == null) {
            return false;
        }
        String normChildCol = childCol.toLowerCase(Locale.ROOT);
        String normParentCol = parentCol.toLowerCase(Locale.ROOT);
        for (ForeignKeyMetadata fk : childTable.outgoingForeignKeys()) {
            if (!matchesTableName(fk.referencedTable(), parentTable.tableName())) {
                continue;
            }
            int idx = fk.childColumns().indexOf(normChildCol);
            if (idx >= 0 && idx < fk.referencedColumns().size()
                    && fk.referencedColumns().get(idx).equalsIgnoreCase(normParentCol)) {
                // Skip 1:1 relationships where the child FK columns themselves have a UNIQUE or PK constraint.
                if (childTable.hasUniqueOrPrimaryKeyCoveredBy(Set.copyOf(fk.childColumns()))) {
                    return false;
                }
                return true;
            }
        }
        return false;
    }

    /**
     * Tells whether {@code dataType} is a PostgreSQL variable-length / TOASTable type prone to
     * wide-row bloat when projected in list queries.
     */
    static boolean isToastableType(String dataType) {
        if (dataType == null) {
            return false;
        }
        String t = dataType.toLowerCase(Locale.ROOT).trim();
        return t.equals("text")
                || t.equals("jsonb")
                || t.equals("json")
                || t.equals("bytea")
                || t.equals("xml")
                || t.equals("tsvector")
                || t.endsWith("[]")
                || t.startsWith("_")
                || t.equals("character varying")
                || t.equals("varchar");
    }

    /**
     * Checks whether any B-tree index on {@code table} already serves {@code sortItems} (in exact
     * forward or exact inverse direction) when all {@code sortItems} use PostgreSQL's default null
     * ordering ({@code ASC NULLS LAST} or {@code DESC NULLS FIRST}).
     */
    static boolean hasMatchingBtreeForSort(TableMetadata table, List<OrderByItem> sortItems, Set<String> fixedEqCols) {
        if (table == null || sortItems.isEmpty()) {
            return false;
        }
        for (OrderByItem item : sortItems) {
            if (!isDefaultPostgresNullsOrder(item)) {
                return false;
            }
        }
        for (IndexMetadata idx : table.indexes()) {
            if (!"btree".equals(idx.accessMethod())
                    || idx.partial()
                    || idx.leadingKeyIsExpression()
                    || idx.columns().size() < sortItems.size()) {
                continue;
            }
            // Skip any leading equality-fixed prefix columns in the index.
            int offset = 0;
            while (offset < idx.columns().size()
                    && fixedEqCols.contains(idx.columns().get(offset))) {
                offset++;
            }
            if (idx.columns().size() - offset < sortItems.size()) {
                continue;
            }
            boolean exactForward = true;
            boolean exactReverse = true;
            for (int i = 0; i < sortItems.size(); i++) {
                OrderByItem item = sortItems.get(i);
                int idxPos = offset + i;
                if (!idx.columns().get(idxPos).equalsIgnoreCase(item.column())) {
                    exactForward = false;
                    exactReverse = false;
                    break;
                }
                boolean idxDesc = idx.isKeyDescending(idxPos);
                if (idxDesc != item.descending()) {
                    exactForward = false;
                }
                if (idxDesc == item.descending()) {
                    exactReverse = false;
                }
            }
            if (exactForward || exactReverse) {
                return true;
            }
        }
        return false;
    }

    static boolean matchesInstance(ColumnRef ref, String instanceKey, String baseTable, Map<String, String> instances) {
        return ref != null && matchesInstance(ref.table(), instanceKey, baseTable, instances);
    }

    static boolean matchesInstance(String qualifier, String instanceKey, String baseTable, Map<String, String> instances) {
        if (qualifier == null) {
            return false;
        }
        String q = qualifier.toLowerCase(Locale.ROOT);
        if (q.equals(instanceKey)) {
            return true;
        }
        if (baseTable != null && matchesTableName(q, baseTable)) {
            int sameBaseCount = 0;
            for (String t : instances.values()) {
                if (matchesTableName(t, baseTable) && ++sameBaseCount > 1) {
                    return false;
                }
            }
            return sameBaseCount == 1;
        }
        return false;
    }

    /**
     * Checks whether {@code ref} resolves to {@code targetBaseTable} within {@code scope}/{@code stmt}.
     * Prevents cross-table column-name collisions (e.g. {@code customers.id} matching {@code orders.id}).
     */
    static boolean belongsToTable(ColumnRef ref, String targetBaseTable, QueryScopeInfo scope, StatementInfo stmt) {
        if (ref == null || targetBaseTable == null) {
            return false;
        }
        String resolved = resolveBaseTable(ref.table(), scope, stmt);
        return resolved != null && matchesTableName(resolved, targetBaseTable);
    }

    private static boolean isDefaultPostgresNullsOrder(OrderByItem item) {
        OrderByItem.NullsOrder nulls = item.nullsOrder();
        if (nulls == OrderByItem.NullsOrder.DEFAULT) {
            return true;
        }
        return item.descending()
                ? nulls == OrderByItem.NullsOrder.FIRST
                : nulls == OrderByItem.NullsOrder.LAST;
    }

    /**
     * Zero-allocation fast-path control-character sanitizer preventing log forging from quoted SQL
     * identifiers containing CR/LF, Unicode line/paragraph separators, or ISO control bytes.
     */
    static String sanitize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') {
                StringBuilder sb = new StringBuilder(raw.length());
                sb.append(raw, 0, i);
                for (int j = i; j < raw.length(); j++) {
                    char ch = raw.charAt(j);
                    sb.append((Character.isISOControl(ch) || ch == '\u2028' || ch == '\u2029') ? ' ' : ch);
                }
                return sb.toString();
            }
        }
        return raw;
    }

    static boolean matchesTableName(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        String na = stripSchema(a).toLowerCase(Locale.ROOT);
        String nb = stripSchema(b).toLowerCase(Locale.ROOT);
        return na.equals(nb);
    }

    static String stripSchema(String table) {
        int dot = table.lastIndexOf('.');
        return dot >= 0 ? table.substring(dot + 1) : table;
    }
}
