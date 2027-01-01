package io.github.wadiobao.dboptz.sql.api.metadata;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable metadata for a single database index.
 *
 * <p>{@link #columns()} preserves the exact index key column order so rules can evaluate B-tree
 * leftmost-prefix eligibility. {@link #expressions()} holds normalised functional index
 * expressions (for example {@code lower(email)}) so rules do not raise false positives when an
 * expression index already covers a predicate. {@link #includedColumns()} captures non-key
 * covering ({@code INCLUDE (...)}) columns, {@link #descendingKeys()} tracks per-key sort
 * direction ({@code pg_index.indoption & 1}), {@link #operatorClasses()} tracks PostgreSQL
 * operator class names ({@code pg_opclass.opcname}, e.g. {@code gin_trgm_ops},
 * {@code text_pattern_ops}), and {@link #nullsNotDistinct()} reflects PostgreSQL 15+
 * {@code UNIQUE NULLS NOT DISTINCT}.
 *
 * @param name             index name; never {@code null}
 * @param accessMethod     index access method (for example {@code btree}, {@code gin}, {@code hash});
 *                         never {@code null}
 * @param columns          ordered key column names (normalised lowercase); never {@code null}, unmodifiable
 * @param expressions      normalised functional index expressions (lowercase, whitespace-collapsed);
 *                         never {@code null}, unmodifiable
 * @param unique           {@code true} if the index enforces uniqueness
 * @param primaryKey       {@code true} if the index backs the primary key
 * @param partial          {@code true} if the index carries a partial predicate ({@code WHERE ...}),
 *                         so it does not cover every row in the table
 * @param includedColumns  non-key covering columns ({@code INCLUDE (...)}), normalised lowercase;
 *                         never {@code null}, unmodifiable
 * @param nullsNotDistinct {@code true} if a PostgreSQL 15+ {@code UNIQUE NULLS NOT DISTINCT} index
 * @param descendingKeys   per-key-position descending flags ({@code true} for {@code DESC}) aligned
 *                         with {@link #columns()}; empty when direction metadata is unavailable
 * @param operatorClasses        per-key-position lowercase operator class names (e.g. {@code gin_trgm_ops})
 *                               aligned with {@link #columns()}; empty when unavailable
 * @param leadingKeyIsExpression {@code true} when key position 0 of this index is a functional
 *                               expression ({@code indkey[0] == 0}), so {@link #columns()}{@code .get(0)}
 *                               is NOT the leading B-tree key
 * @since 0.1.0
 */
public record IndexMetadata(
        String name,
        String accessMethod,
        List<String> columns,
        Set<String> expressions,
        boolean unique,
        boolean primaryKey,
        boolean partial,
        List<String> includedColumns,
        boolean nullsNotDistinct,
        List<Boolean> descendingKeys,
        List<String> operatorClasses,
        boolean leadingKeyIsExpression) {

    public IndexMetadata {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(accessMethod, "accessMethod");
        accessMethod = accessMethod.toLowerCase(Locale.ROOT);
        columns = List.copyOf(columns);
        expressions = Set.copyOf(expressions);
        includedColumns = includedColumns == null || includedColumns.isEmpty()
                ? List.of() : List.copyOf(includedColumns);
        descendingKeys = descendingKeys == null || descendingKeys.isEmpty()
                ? List.of() : List.copyOf(descendingKeys);
        operatorClasses = operatorClasses == null || operatorClasses.isEmpty()
                ? List.of() : List.copyOf(operatorClasses);
    }

    /** Backward-compatible 11-arg constructor assuming key position 0 is a plain column. */
    public IndexMetadata(
            String name,
            String accessMethod,
            List<String> columns,
            Set<String> expressions,
            boolean unique,
            boolean primaryKey,
            boolean partial,
            List<String> includedColumns,
            boolean nullsNotDistinct,
            List<Boolean> descendingKeys,
            List<String> operatorClasses) {
        this(name, accessMethod, columns, expressions, unique, primaryKey, partial,
                includedColumns, nullsNotDistinct, descendingKeys, operatorClasses, false);
    }

    /** Backward-compatible 7-arg constructor without covering/direction/opclass extensions. */
    public IndexMetadata(
            String name,
            String accessMethod,
            List<String> columns,
            Set<String> expressions,
            boolean unique,
            boolean primaryKey,
            boolean partial) {
        this(name, accessMethod, columns, expressions, unique, primaryKey, partial,
                List.of(), false, List.of(), List.of());
    }

    /** Backward-compatible 6-arg constructor assuming a non-partial (full) index. */
    public IndexMetadata(
            String name,
            String accessMethod,
            List<String> columns,
            Set<String> expressions,
            boolean unique,
            boolean primaryKey) {
        this(name, accessMethod, columns, expressions, unique, primaryKey, false,
                List.of(), false, List.of(), List.of());
    }

    /**
     * Tells whether this index is a B-tree index whose leading key column matches {@code column}.
     *
     * @param normalizedColumn lowercase column name; never {@code null}
     * @return {@code true} if {@code column} is the leftmost column of a B-tree index
     */
    public boolean isBtreeLeadingColumn(String normalizedColumn) {
        return "btree".equals(accessMethod)
                && !leadingKeyIsExpression
                && !columns.isEmpty()
                && columns.get(0).equals(normalizedColumn);
    }

    /**
     * Tells whether this index covers the given normalised expression (for example {@code lower(email)}).
     *
     * @param normalizedExpression lowercase, whitespace-collapsed expression; never {@code null}
     * @return {@code true} if the index defines this expression
     */
    public boolean coversExpression(String normalizedExpression) {
        return expressions.contains(normalizedExpression);
    }

    /**
     * Tells whether {@code normalizedColumn} is covered either as a key column or an
     * {@code INCLUDE} payload column on this index.
     *
     * @param normalizedColumn lowercase column name
     * @return {@code true} if present in {@link #columns()} or {@link #includedColumns()}
     * @since 0.6.0
     */
    public boolean coversColumn(String normalizedColumn) {
        return normalizedColumn != null
                && (columns.contains(normalizedColumn) || includedColumns.contains(normalizedColumn));
    }

    /**
     * Tells whether key column at 0-based {@code position} is declared {@code DESC}.
     *
     * @param position 0-based key position
     * @return {@code true} if explicitly descending, {@code false} if ascending or unknown
     * @since 0.6.0
     */
    public boolean isKeyDescending(int position) {
        return position >= 0 && position < descendingKeys.size() && Boolean.TRUE.equals(descendingKeys.get(position));
    }

    /**
     * Tells whether any key on this index uses the given case-insensitive operator class
     * (for example {@code "gin_trgm_ops"} or {@code "text_pattern_ops"}).
     *
     * @param opClass operator class name
     * @return {@code true} if present
     * @since 0.6.0
     */
    public boolean hasOperatorClass(String opClass) {
        if (opClass == null || operatorClasses.isEmpty()) {
            return false;
        }
        String lower = opClass.toLowerCase(Locale.ROOT);
        for (String oc : operatorClasses) {
            if (lower.equals(oc)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Tells whether the specific key column {@code normalizedColumn} uses {@code opClass}
     * (checking exact column position when {@link #operatorClasses()} is aligned with
     * {@link #columns()}, preventing composite indexes from matching a different column's opclass).
     *
     * @param normalizedColumn lowercase column name
     * @param opClass          operator class name (e.g. {@code "gin_trgm_ops"})
     * @return {@code true} if {@code normalizedColumn} is indexed with {@code opClass}
     * @since 0.6.0
     */
    public boolean hasOperatorClassForColumn(String normalizedColumn, String opClass) {
        if (normalizedColumn == null || opClass == null || operatorClasses.isEmpty()) {
            return false;
        }
        int colIdx = columns.indexOf(normalizedColumn);
        if (colIdx < 0) {
            return false;
        }
        String lower = opClass.toLowerCase(Locale.ROOT);
        if (operatorClasses.size() == columns.size()) {
            return lower.equals(operatorClasses.get(colIdx));
        }
        // Fallback when caller supplied a single-element opclass list for a single-column index.
        return columns.size() == 1 && lower.equals(operatorClasses.get(0));
    }
}
