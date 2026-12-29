package io.github.wadiobao.dboptz.sql.api;

import java.util.Objects;

/**
 * Immutable summary of a predicate comparison between a table column and either a bound JDBC
 * parameter ({@code ?}) or a SQL literal, used for implicit type-cast detection and unique-key
 * point-lookup recognition.
 *
 * <p>No literal values are ever stored — only the 1-based parameter index or the coarse
 * {@link ParamType} category.
 *
 * @param table       resolved table name, or {@code null} if unqualified in a multi-table query
 * @param column      normalised lowercase column name; never {@code null}
 * @param paramIndex  1-based JDBC parameter index if compared against {@code ?}, or {@code null}
 * @param literalType coarse type category if compared against a SQL literal, or {@code null}
 * @param equality    {@code true} if the comparison is an equality predicate ({@code =})
 * @since 0.3.0
 */
public record ColumnComparisonRef(
        String table,
        String column,
        Integer paramIndex,
        ParamType literalType,
        boolean equality) {

    public ColumnComparisonRef {
        Objects.requireNonNull(column, "column");
    }
}
