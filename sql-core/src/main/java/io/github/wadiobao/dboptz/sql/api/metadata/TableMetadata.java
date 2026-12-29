package io.github.wadiobao.dboptz.sql.api.metadata;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable metadata for a database table, including its columns (in schema definition order),
 * indexes, planner/activity statistics, and foreign keys.
 *
 * @param schema              normalised lowercase schema name; never {@code null}
 * @param tableName           normalised lowercase table name; never {@code null}
 * @param columns             columns keyed by normalised lowercase column name; never {@code null}
 * @param columnOrder         column names in database definition order ({@code pg_attribute.attnum})
 * @param indexes             indexes defined on this table; never {@code null}
 * @param stats               table row-count and analyze statistics; never {@code null}
 * @param outgoingForeignKeys foreign keys defined on this table referencing parent tables
 * @param incomingForeignKeys foreign keys on child tables referencing this table
 * @param semanticTags        schema-level {@code @sqloptz:*} semantic tags parsed from table comments
 * @since 0.1.0
 */
public record TableMetadata(
        String schema,
        String tableName,
        Map<String, ColumnMetadata> columns,
        List<String> columnOrder,
        List<IndexMetadata> indexes,
        TableStatsMetadata stats,
        List<ForeignKeyMetadata> outgoingForeignKeys,
        List<ForeignKeyMetadata> incomingForeignKeys,
        Map<String, String> semanticTags) {

    public TableMetadata {
        Objects.requireNonNull(schema, "schema");
        Objects.requireNonNull(tableName, "tableName");
        columns = Map.copyOf(columns);
        columnOrder = List.copyOf(columnOrder);
        indexes = List.copyOf(indexes);
        stats = stats == null ? TableStatsMetadata.UNKNOWN : stats;
        outgoingForeignKeys = outgoingForeignKeys == null ? List.of() : List.copyOf(outgoingForeignKeys);
        incomingForeignKeys = incomingForeignKeys == null ? List.of() : List.copyOf(incomingForeignKeys);
        semanticTags = semanticTags == null ? Map.of() : Map.copyOf(semanticTags);
    }

    /** Backward-compatible 8-arg constructor without semantic tags (v0.3.0). */
    public TableMetadata(
            String schema,
            String tableName,
            Map<String, ColumnMetadata> columns,
            List<String> columnOrder,
            List<IndexMetadata> indexes,
            TableStatsMetadata stats,
            List<ForeignKeyMetadata> outgoingForeignKeys,
            List<ForeignKeyMetadata> incomingForeignKeys) {
        this(schema, tableName, columns, columnOrder, indexes, stats,
                outgoingForeignKeys, incomingForeignKeys, Map.of());
    }

    /** Backward-compatible 5-arg constructor without stats or foreign-key metadata. */
    public TableMetadata(
            String schema,
            String tableName,
            Map<String, ColumnMetadata> columns,
            List<String> columnOrder,
            List<IndexMetadata> indexes) {
        this(schema, tableName, columns, columnOrder, indexes, TableStatsMetadata.UNKNOWN, List.of(), List.of());
    }

    /**
     * Convenience constructor when explicit column ordering is not supplied (preserves iteration
     * order of {@code columns.keySet()}).
     */
    public TableMetadata(
            String schema,
            String tableName,
            Map<String, ColumnMetadata> columns,
            List<IndexMetadata> indexes) {
        this(schema, tableName, columns, new ArrayList<>(columns.keySet()), indexes,
                TableStatsMetadata.UNKNOWN, List.of(), List.of());
    }

    /**
     * Tells whether {@code column} is the leading column of at least one B-tree index on this table.
     *
     * @param column column name (case-insensitive)
     * @return {@code true} if a B-tree index leads with {@code column}
     */
    public boolean hasBtreeLeadingIndex(String column) {
        if (column == null) {
            return false;
        }
        String norm = column.toLowerCase(Locale.ROOT);
        for (IndexMetadata index : indexes) {
            if (index.isBtreeLeadingColumn(norm)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Tells whether any B-tree index on this table contains {@code column} in any key position.
     *
     * @param column column name (case-insensitive)
     * @return {@code true} if {@code column} participates in any B-tree index
     * @since 0.3.0
     */
    public boolean isIndexedColumn(String column) {
        if (column == null) {
            return false;
        }
        String norm = column.toLowerCase(Locale.ROOT);
        for (IndexMetadata index : indexes) {
            if (index.columns().contains(norm)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Tells whether any index on this table covers the given normalised expression.
     *
     * @param normalizedExpression lowercase, whitespace-collapsed expression
     * @return {@code true} if a functional/expression index matches
     */
    public boolean hasExpressionIndex(String normalizedExpression) {
        if (normalizedExpression == null) {
            return false;
        }
        for (IndexMetadata index : indexes) {
            if (index.coversExpression(normalizedExpression)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the ordered primary-key columns of this table, or an empty list if none is known.
     *
     * @return primary-key column names in key order
     * @since 0.3.0
     */
    public List<String> primaryKeyColumns() {
        for (IndexMetadata index : indexes) {
            if (index.primaryKey() && !index.columns().isEmpty()) {
                return index.columns();
            }
        }
        return List.of();
    }

    /**
     * Tells whether {@code equalityColumns} fully covers the key columns of any {@code PRIMARY KEY}
     * or {@code UNIQUE} index on this table (meaning an equality query returns at most one row).
     *
     * @param equalityColumns lowercase column names constrained by {@code =} predicates
     * @return {@code true} if a unique/PK index guarantees at most one row
     * @since 0.3.0
     */
    public boolean hasUniqueOrPrimaryKeyCoveredBy(Set<String> equalityColumns) {
        if (equalityColumns == null || equalityColumns.isEmpty()) {
            return false;
        }
        for (IndexMetadata index : indexes) {
            if ((index.primaryKey() || index.unique())
                    && !index.columns().isEmpty()
                    && equalityColumns.containsAll(index.columns())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Tells whether this table carries the given {@code @sqloptz:<tag>} semantic annotation.
     *
     * @param tag case-insensitive tag name (without the {@code @sqloptz:} prefix)
     * @return {@code true} if the tag is present on this table
     * @since 0.4.0
     */
    public boolean hasSemanticTag(String tag) {
        return tag != null && semanticTags.containsKey(tag.toLowerCase(Locale.ROOT));
    }

    /**
     * Returns the optional argument of a semantic tag (for example {@code "org_id"} for
     * {@code @sqloptz:tenant-scoped(org_id)}), or {@code null} if the tag is absent or has no arg.
     *
     * @param tag case-insensitive tag name (without the {@code @sqloptz:} prefix)
     * @return non-blank tag argument or {@code null}
     * @since 0.4.0
     */
    public String semanticTagArgument(String tag) {
        if (tag == null) {
            return null;
        }
        String arg = semanticTags.get(tag.toLowerCase(Locale.ROOT));
        return (arg == null || arg.isBlank()) ? null : arg;
    }
}
