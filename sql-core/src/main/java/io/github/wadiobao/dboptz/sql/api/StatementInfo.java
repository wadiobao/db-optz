package io.github.wadiobao.dboptz.sql.api;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable summary of one parsed SQL statement.
 *
 * <p>Instances are safe to share between threads. They contain no literal values from the
 * original SQL text.
 *
 * @param kind                   the category of the outermost statement; never {@code null}
 * @param tables                 names of all tables the statement refers to; never {@code null}
 * @param modifiedTables         names of tables targeted by non-append mutations; never {@code null}
 * @param columns                all column references extracted from the statement; never {@code null}
 * @param functionsOnColumns     function-wrapped column references in {@code WHERE}/{@code JOIN ON}
 * @param hasWhere               {@code true} if a {@code SELECT}, {@code UPDATE} or {@code DELETE}
 *                               has a {@code WHERE} clause
 * @param hasLimit               {@code true} if a plain {@code SELECT} has a row limit clause
 * @param selectsAllColumns      {@code true} if any {@code SELECT} list contains {@code *} / {@code t.*}
 * @param hasLeadingWildcardLike {@code true} if a {@code LIKE}/{@code ILIKE} pattern starts with {@code %}
 * @param likeParamIndexes       1-based JDBC parameter indexes used as {@code LIKE}/{@code ILIKE} patterns
 * @param hasUnsafeWrite         {@code true} if an {@code UPDATE}/{@code DELETE} lacks an effective {@code WHERE}
 * @param maxOffset              largest literal {@code OFFSET} found, or {@code null}
 * @param offsetParamIndexes     1-based JDBC parameter indexes used as {@code OFFSET} values
 * @param effects                what the statement may do, including inside nested parts; never {@code null}
 * @param filterColumns          columns referenced inside {@code WHERE}/{@code JOIN ON} predicates
 * @param columnComparisons      column comparisons against {@code ?} or typed literals
 * @param hasAggregateOrGroupBy  {@code true} if a {@code SELECT} uses aggregate functions or {@code GROUP BY}
 * @param maxInListSize          largest {@code IN (...)} expression list size found (0 if none)
 * @param orderByColumns         outermost {@code ORDER BY} expressions (column + direction)
 * @param scopes                 per-query-block structural scopes (CTE, subquery, outer block)
 * @param complexity             compact complexity and row-locking metrics
 * @param valueReturningColumns  columns returned in {@code SELECT}/{@code RETURNING} projections
 *                               or referenced in non-existence/non-null-check expressions
 *                               (excluding sole occurrences in plain {@code COUNT(col)} or
 *                               {@code col IS [NOT] NULL})
 * @param unscopedModifiedTables names of tables targeted by non-scoped mutations that bypass
 *                               {@code UPDATE}/{@code DELETE} {@code WHERE} scopes (such as
 *                               {@code ON CONFLICT DO UPDATE}, {@code MERGE}, {@code TRUNCATE},
 *                               {@code DROP}, {@code ALTER}, {@code SELECT INTO}, {@code COPY FROM})
 * @param hasReturning           {@code true} if the statement has a {@code RETURNING} clause
 *                               (or {@code COPY ... TO} row export)
 * @since 0.1.0
 */
public record StatementInfo(
        StatementKind kind,
        Set<String> tables,
        Set<String> modifiedTables,
        Set<ColumnRef> columns,
        Set<FunctionOnColumnRef> functionsOnColumns,
        boolean hasWhere,
        boolean hasLimit,
        boolean selectsAllColumns,
        boolean hasLeadingWildcardLike,
        Set<Integer> likeParamIndexes,
        boolean hasUnsafeWrite,
        Long maxOffset,
        Set<Integer> offsetParamIndexes,
        Effects effects,
        Set<ColumnRef> filterColumns,
        Set<ColumnComparisonRef> columnComparisons,
        boolean hasAggregateOrGroupBy,
        int maxInListSize,
        List<String> orderByColumns,
        List<QueryScopeInfo> scopes,
        QueryComplexity complexity,
        Set<ColumnRef> valueReturningColumns,
        Set<String> unscopedModifiedTables,
        boolean hasReturning) {

    public StatementInfo {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(effects, "effects");
        tables = Set.copyOf(tables);
        modifiedTables = Set.copyOf(modifiedTables);
        columns = Set.copyOf(columns);
        functionsOnColumns = Set.copyOf(functionsOnColumns);
        likeParamIndexes = Set.copyOf(likeParamIndexes);
        offsetParamIndexes = Set.copyOf(offsetParamIndexes);
        filterColumns = filterColumns == null ? Set.of() : Set.copyOf(filterColumns);
        columnComparisons = columnComparisons == null ? Set.of() : Set.copyOf(columnComparisons);
        orderByColumns = orderByColumns == null ? List.of() : List.copyOf(orderByColumns);
        scopes = scopes == null ? List.of() : List.copyOf(scopes);
        complexity = complexity == null ? QueryComplexity.EMPTY : complexity;
        valueReturningColumns = valueReturningColumns == null ? Set.of() : Set.copyOf(valueReturningColumns);
        unscopedModifiedTables = unscopedModifiedTables == null ? Set.of() : Set.copyOf(unscopedModifiedTables);
    }

    /** Backward-compatible 22-arg constructor (v0.5.0). */
    public StatementInfo(
            StatementKind kind,
            Set<String> tables,
            Set<String> modifiedTables,
            Set<ColumnRef> columns,
            Set<FunctionOnColumnRef> functionsOnColumns,
            boolean hasWhere,
            boolean hasLimit,
            boolean selectsAllColumns,
            boolean hasLeadingWildcardLike,
            Set<Integer> likeParamIndexes,
            boolean hasUnsafeWrite,
            Long maxOffset,
            Set<Integer> offsetParamIndexes,
            Effects effects,
            Set<ColumnRef> filterColumns,
            Set<ColumnComparisonRef> columnComparisons,
            boolean hasAggregateOrGroupBy,
            int maxInListSize,
            List<String> orderByColumns,
            List<QueryScopeInfo> scopes,
            QueryComplexity complexity,
            Set<ColumnRef> valueReturningColumns) {
        this(kind, tables, modifiedTables, columns, functionsOnColumns, hasWhere, hasLimit,
                selectsAllColumns, hasLeadingWildcardLike, likeParamIndexes, hasUnsafeWrite,
                maxOffset, offsetParamIndexes, effects, filterColumns, columnComparisons,
                hasAggregateOrGroupBy, maxInListSize, orderByColumns, scopes, complexity,
                valueReturningColumns, Set.of(), false);
    }

    /** Backward-compatible 21-arg constructor (v0.4.0). */
    public StatementInfo(
            StatementKind kind,
            Set<String> tables,
            Set<String> modifiedTables,
            Set<ColumnRef> columns,
            Set<FunctionOnColumnRef> functionsOnColumns,
            boolean hasWhere,
            boolean hasLimit,
            boolean selectsAllColumns,
            boolean hasLeadingWildcardLike,
            Set<Integer> likeParamIndexes,
            boolean hasUnsafeWrite,
            Long maxOffset,
            Set<Integer> offsetParamIndexes,
            Effects effects,
            Set<ColumnRef> filterColumns,
            Set<ColumnComparisonRef> columnComparisons,
            boolean hasAggregateOrGroupBy,
            int maxInListSize,
            List<String> orderByColumns,
            List<QueryScopeInfo> scopes,
            QueryComplexity complexity) {
        this(kind, tables, modifiedTables, columns, functionsOnColumns, hasWhere, hasLimit,
                selectsAllColumns, hasLeadingWildcardLike, likeParamIndexes, hasUnsafeWrite,
                maxOffset, offsetParamIndexes, effects, filterColumns, columnComparisons,
                hasAggregateOrGroupBy, maxInListSize, orderByColumns, scopes, complexity, columns);
    }

    /** Backward-compatible 19-arg constructor (v0.3.0). */
    public StatementInfo(
            StatementKind kind,
            Set<String> tables,
            Set<String> modifiedTables,
            Set<ColumnRef> columns,
            Set<FunctionOnColumnRef> functionsOnColumns,
            boolean hasWhere,
            boolean hasLimit,
            boolean selectsAllColumns,
            boolean hasLeadingWildcardLike,
            Set<Integer> likeParamIndexes,
            boolean hasUnsafeWrite,
            Long maxOffset,
            Set<Integer> offsetParamIndexes,
            Effects effects,
            Set<ColumnRef> filterColumns,
            Set<ColumnComparisonRef> columnComparisons,
            boolean hasAggregateOrGroupBy,
            int maxInListSize,
            List<String> orderByColumns) {
        this(kind, tables, modifiedTables, columns, functionsOnColumns, hasWhere, hasLimit,
                selectsAllColumns, hasLeadingWildcardLike, likeParamIndexes, hasUnsafeWrite,
                maxOffset, offsetParamIndexes, effects, filterColumns, columnComparisons,
                hasAggregateOrGroupBy, maxInListSize, orderByColumns, List.of(), QueryComplexity.EMPTY, columns);
    }

    /** Backward-compatible 14-arg constructor (v0.1.0 / v0.2.0). */
    public StatementInfo(
            StatementKind kind,
            Set<String> tables,
            Set<String> modifiedTables,
            Set<ColumnRef> columns,
            Set<FunctionOnColumnRef> functionsOnColumns,
            boolean hasWhere,
            boolean hasLimit,
            boolean selectsAllColumns,
            boolean hasLeadingWildcardLike,
            Set<Integer> likeParamIndexes,
            boolean hasUnsafeWrite,
            Long maxOffset,
            Set<Integer> offsetParamIndexes,
            Effects effects) {
        this(kind, tables, modifiedTables, columns, functionsOnColumns, hasWhere, hasLimit,
                selectsAllColumns, hasLeadingWildcardLike, likeParamIndexes, hasUnsafeWrite,
                maxOffset, offsetParamIndexes, effects,
                Set.of(), Set.of(), false, 0, List.of());
    }

    /** Convenience constructor when column references and lint metrics are not populated. */
    public StatementInfo(
            StatementKind kind,
            Set<String> tables,
            boolean hasWhere,
            boolean hasLimit,
            boolean selectsAllColumns,
            Effects effects) {
        this(kind, tables, Set.of(), Set.of(), Set.of(), hasWhere, hasLimit, selectsAllColumns,
                false, Set.of(), false, null, Set.of(), effects,
                Set.of(), Set.of(), false, 0, List.of());
    }
}
