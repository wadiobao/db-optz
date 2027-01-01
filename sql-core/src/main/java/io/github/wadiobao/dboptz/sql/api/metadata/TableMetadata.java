package io.github.wadiobao.dboptz.sql.api.metadata;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable metadata for a database table, including its columns (in schema definition order),
 * indexes, planner/activity statistics, foreign keys, and precomputed semantic-tag lookups.
 *
 * @since 0.1.0
 */
public final class TableMetadata {

    private final String schema;
    private final String tableName;
    private final Map<String, ColumnMetadata> columns;
    private final List<String> columnOrder;
    private final List<IndexMetadata> indexes;
    private final TableStatsMetadata stats;
    private final List<ForeignKeyMetadata> outgoingForeignKeys;
    private final List<ForeignKeyMetadata> incomingForeignKeys;
    private final Map<String, String> semanticTags;
    private final Set<String> taggedColumnNames;
    private final Map<String, Set<String>> columnsBySemanticTag;
    private final Set<String> btreeLeadingColumns;
    private final Set<String> indexedColumns;
    private final boolean partitioned;

    /**
     * Full constructor for table metadata, including partitioned-table flag ({@code relkind = 'p'}).
     *
     * @param schema              normalised lowercase schema name; never {@code null}
     * @param tableName           normalised lowercase table name; never {@code null}
     * @param columns             columns keyed by normalised lowercase column name; never {@code null}
     * @param columnOrder         column names in database definition order ({@code pg_attribute.attnum})
     * @param indexes             indexes defined on this table; never {@code null}
     * @param stats               table row-count and analyze statistics; never {@code null}
     * @param outgoingForeignKeys foreign keys defined on this table referencing parent tables
     * @param incomingForeignKeys foreign keys on child tables referencing this table
     * @param semanticTags        schema-level {@code @dboptz:*} / {@code @sqloptz:*} semantic tags
     * @param partitioned         {@code true} when backed by a declarative partitioned parent table
     *                            ({@code relkind = 'p'}), where {@code CREATE INDEX CONCURRENTLY}
     *                            is unsupported directly on the parent
     * @since 0.6.0
     */
    public TableMetadata(
            String schema,
            String tableName,
            Map<String, ColumnMetadata> columns,
            List<String> columnOrder,
            List<IndexMetadata> indexes,
            TableStatsMetadata stats,
            List<ForeignKeyMetadata> outgoingForeignKeys,
            List<ForeignKeyMetadata> incomingForeignKeys,
            Map<String, String> semanticTags,
            boolean partitioned) {
        this.schema = Objects.requireNonNull(schema, "schema");
        this.tableName = Objects.requireNonNull(tableName, "tableName");
        this.columns = Map.copyOf(columns);
        this.columnOrder = List.copyOf(columnOrder);
        this.indexes = List.copyOf(indexes);
        this.stats = stats == null ? TableStatsMetadata.UNKNOWN : stats;
        this.outgoingForeignKeys = outgoingForeignKeys == null ? List.of() : List.copyOf(outgoingForeignKeys);
        this.incomingForeignKeys = incomingForeignKeys == null ? List.of() : List.copyOf(incomingForeignKeys);
        this.semanticTags = semanticTags == null ? Map.of() : Map.copyOf(semanticTags);
        this.partitioned = partitioned;

        Set<String> taggedCols = null;
        Map<String, Set<String>> byTag = null;
        for (Map.Entry<String, ColumnMetadata> entry : this.columns.entrySet()) {
            ColumnMetadata cm = entry.getValue();
            if (cm != null && !cm.semanticTags().isEmpty()) {
                if (taggedCols == null) {
                    taggedCols = new HashSet<>();
                    byTag = new HashMap<>();
                }
                taggedCols.add(entry.getKey());
                for (String tag : cm.semanticTags().keySet()) {
                    byTag.computeIfAbsent(tag.toLowerCase(Locale.ROOT), k -> new HashSet<>())
                            .add(entry.getKey());
                }
            }
        }
        this.taggedColumnNames = taggedCols == null ? Set.of() : Set.copyOf(taggedCols);
        if (byTag == null) {
            this.columnsBySemanticTag = Map.of();
        } else {
            Map<String, Set<String>> frozen = new HashMap<>(byTag.size() * 2);
            for (Map.Entry<String, Set<String>> e : byTag.entrySet()) {
                frozen.put(e.getKey(), Set.copyOf(e.getValue()));
            }
            this.columnsBySemanticTag = Map.copyOf(frozen);
        }

        Set<String> btreeLeaders = null;
        Set<String> allIndexed = null;
        for (IndexMetadata idx : this.indexes) {
            if (!idx.columns().isEmpty()) {
                if (allIndexed == null) {
                    allIndexed = new HashSet<>();
                }
                allIndexed.addAll(idx.columns());
                if ("btree".equals(idx.accessMethod())) {
                    if (btreeLeaders == null) {
                        btreeLeaders = new HashSet<>();
                    }
                    btreeLeaders.add(idx.columns().get(0));
                }
            }
        }
        this.btreeLeadingColumns = btreeLeaders == null ? Set.of() : Set.copyOf(btreeLeaders);
        this.indexedColumns = allIndexed == null ? Set.of() : Set.copyOf(allIndexed);
    }

    /** Backward-compatible 9-arg constructor assuming a non-partitioned table (v0.4.0). */
    public TableMetadata(
            String schema,
            String tableName,
            Map<String, ColumnMetadata> columns,
            List<String> columnOrder,
            List<IndexMetadata> indexes,
            TableStatsMetadata stats,
            List<ForeignKeyMetadata> outgoingForeignKeys,
            List<ForeignKeyMetadata> incomingForeignKeys,
            Map<String, String> semanticTags) {
        this(schema, tableName, columns, columnOrder, indexes, stats,
                outgoingForeignKeys, incomingForeignKeys, semanticTags, false);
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

    /** Returns the normalised lowercase schema name. */
    public String schema() {
        return schema;
    }

    /** Returns the normalised lowercase table name. */
    public String tableName() {
        return tableName;
    }

    /** Returns columns keyed by normalised lowercase column name. */
    public Map<String, ColumnMetadata> columns() {
        return columns;
    }

    /** Returns column names in database definition order. */
    public List<String> columnOrder() {
        return columnOrder;
    }

    /** Returns indexes defined on this table. */
    public List<IndexMetadata> indexes() {
        return indexes;
    }

    /** Returns table row-count and analyze statistics. */
    public TableStatsMetadata stats() {
        return stats;
    }

    /** Returns outgoing foreign keys defined on this table. */
    public List<ForeignKeyMetadata> outgoingForeignKeys() {
        return outgoingForeignKeys;
    }

    /** Returns incoming foreign keys on child tables referencing this table. */
    public List<ForeignKeyMetadata> incomingForeignKeys() {
        return incomingForeignKeys;
    }

    /** Returns schema-level semantic tags parsed from table comments. */
    public Map<String, String> semanticTags() {
        return semanticTags;
    }

    /**
     * Returns {@code true} when this table is a declarative partitioned parent table
     * ({@code relkind = 'p'} in PostgreSQL).
     *
     * @since 0.6.0
     */
    public boolean partitioned() {
        return partitioned;
    }

    /**
     * Tells in {@code O(1)} whether at least one column on this table carries any semantic tag
     * (such as {@code @dboptz:pii} or {@code @dboptz:balance}).
     *
     * @return {@code true} if any column has semantic tags
     * @since 0.5.0
     */
    public boolean hasTaggedColumns() {
        return !taggedColumnNames.isEmpty();
    }

    /**
     * Returns the precomputed unmodifiable set of normalised lowercase column names that carry
     * at least one semantic tag.
     *
     * @return unmodifiable set of tagged column names; empty when none are tagged
     * @since 0.5.0
     */
    public Set<String> taggedColumnNames() {
        return taggedColumnNames;
    }

    /**
     * Tells in {@code O(1)} whether at least one column on this table carries the given
     * case-insensitive semantic tag (for example {@code "pii"}).
     *
     * @param tag case-insensitive tag name (without prefix)
     * @return {@code true} if any column has {@code tag}
     * @since 0.5.0
     */
    public boolean hasColumnWithSemanticTag(String tag) {
        return tag != null
                && !columnsBySemanticTag.isEmpty()
                && columnsBySemanticTag.containsKey(tag.toLowerCase(Locale.ROOT));
    }

    /**
     * Returns the precomputed unmodifiable set of normalised lowercase column names carrying the
     * given case-insensitive semantic tag, or an empty set if none.
     *
     * @param tag case-insensitive tag name (without prefix)
     * @return unmodifiable set of column names carrying {@code tag}
     * @since 0.5.0
     */
    public Set<String> columnsWithSemanticTag(String tag) {
        if (tag == null || columnsBySemanticTag.isEmpty()) {
            return Set.of();
        }
        return columnsBySemanticTag.getOrDefault(tag.toLowerCase(Locale.ROOT), Set.of());
    }

    /**
     * Tells whether {@code column} is the leading column of at least one B-tree index on this table.
     *
     * @param column column name (case-insensitive)
     * @return {@code true} if a B-tree index leads with {@code column}
     */
    public boolean hasBtreeLeadingIndex(String column) {
        if (column == null || btreeLeadingColumns.isEmpty()) {
            return false;
        }
        return btreeLeadingColumns.contains(column.toLowerCase(Locale.ROOT));
    }

    /**
     * Tells whether any index on this table contains {@code column} in any key position.
     *
     * @param column column name (case-insensitive)
     * @return {@code true} if {@code column} participates in any index
     * @since 0.3.0
     */
    public boolean isIndexedColumn(String column) {
        if (column == null || indexedColumns.isEmpty()) {
            return false;
        }
        return indexedColumns.contains(column.toLowerCase(Locale.ROOT));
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
     * Tells whether {@code equalityColumns} fully covers the key columns of any non-partial,
     * non-expression {@code PRIMARY KEY} or {@code UNIQUE} index on this table (meaning an
     * equality query returns at most one row across the whole table).
     *
     * @param equalityColumns lowercase column names constrained by {@code =} predicates
     * @return {@code true} if a full unique/PK index guarantees at most one row
     * @since 0.3.0
     */
    public boolean hasUniqueOrPrimaryKeyCoveredBy(Set<String> equalityColumns) {
        if (equalityColumns == null || equalityColumns.isEmpty()) {
            return false;
        }
        for (IndexMetadata index : indexes) {
            if ((index.primaryKey() || index.unique())
                    && !index.partial()
                    && index.expressions().isEmpty()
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

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof TableMetadata that)) {
            return false;
        }
        return schema.equals(that.schema)
                && tableName.equals(that.tableName)
                && columns.equals(that.columns)
                && columnOrder.equals(that.columnOrder)
                && indexes.equals(that.indexes)
                && stats.equals(that.stats)
                && outgoingForeignKeys.equals(that.outgoingForeignKeys)
                && incomingForeignKeys.equals(that.incomingForeignKeys)
                && semanticTags.equals(that.semanticTags)
                && partitioned == that.partitioned;
    }

    @Override
    public int hashCode() {
        return Objects.hash(schema, tableName, columns, columnOrder, indexes, stats,
                outgoingForeignKeys, incomingForeignKeys, semanticTags, partitioned);
    }

    @Override
    public String toString() {
        return "TableMetadata[schema=" + schema
                + ", tableName=" + tableName
                + ", columns=" + columns
                + ", columnOrder=" + columnOrder
                + ", indexes=" + indexes
                + ", stats=" + stats
                + ", outgoingForeignKeys=" + outgoingForeignKeys
                + ", incomingForeignKeys=" + incomingForeignKeys
                + ", semanticTags=" + semanticTags
                + ", partitioned=" + partitioned
                + "]";
    }
}
