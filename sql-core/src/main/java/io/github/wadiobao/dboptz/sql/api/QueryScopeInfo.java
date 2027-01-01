package io.github.wadiobao.dboptz.sql.api;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Per-query-block structural summary extracted in a single AST pass for scope-sensitive security
 * rules (such as multi-tenant isolation, optimistic-lock / atomic balance updates, and mandatory
 * {@code INSERT} column guards).
 *
 * @param kind                         statement kind of this block; never {@code null}
 * @param tables                       base tables directly referenced in this block (excluding CTE aliases)
 * @param tableInstances               distinct lexical table occurrences in this block keyed by
 *                                     normalised alias (or normalised table name when unaliased) to
 *                                     raw base table name
 * @param conjunctiveEqualityColumns   columns constrained by top-level {@code AND} equality against
 *                                     bound literals/parameters ({@code = ?}, {@code = 1},
 *                                     non-negated literal/param {@code IN (...)}, or {@code = ANY(?)})
 *                                     including undirected {@code INNER JOIN} and directed
 *                                     ({@code left -> right}) {@code LEFT JOIN} propagation
 * @param conjunctiveFilterColumns     columns constrained by any top-level {@code AND} comparison
 *                                     ({@code =}, {@code >=}, {@code >}, {@code <=}, {@code <},
 *                                     {@code IN}, {@code BETWEEN}) in this block
 * @param insertTargetColumns          explicit target column names in {@code INSERT INTO t (c1, c2)}
 * @param insertNullColumns            explicit {@code INSERT} target columns bound to literal {@code NULL}
 * @param hasExplicitInsertColumns     {@code true} when an {@code INSERT} explicitly lists target columns
 * @param hasOuterJoin                 {@code true} if this block contains a {@code LEFT}, {@code RIGHT},
 *                                     or {@code FULL OUTER JOIN}
 * @param updateTargetColumns          columns assigned in {@code UPDATE ... SET col = ...}
 * @param multiValueEqualityColumns    columns constrained only via multi-value {@code IN (v1, v2, ...)}
 *                                     or {@code = ANY(?)}
 * @param selfReferencingUpdateColumns {@code UPDATE SET} target columns assigned via strict atomic
 *                                     relative delta ({@code target_col + delta} or
 *                                     {@code target_col - delta} with matching qualifier and
 *                                     non-self-referencing delta)
 * @param conjunctiveLowerBoundColumns columns constrained by a top-level {@code AND} lower-bound
 *                                     predicate against a bound non-negative scalar or parameter
 *                                     ({@code col >= ?}, {@code col > ?}, {@code ? <= col},
 *                                     {@code ? < col}, or {@code col BETWEEN start AND end})
 * @param conjunctiveBoundValues       literal-free bound parameter indexes and SHA-256 literal
 *                                     hashes associated with conjunctive equality columns
 *                                     (including propagated join equalities) for anti-IDOR tenant
 *                                     verification against {@code OptzTenantContext}
 * @param insertBoundValues            literal-free bound parameter indexes and SHA-256 literal
 *                                     hashes assigned to explicit {@code INSERT ... VALUES} target
 *                                     columns across all inserted rows
 * @param nonSargableExprColumns       predicate columns wrapped in non-sargable arithmetic
 *                                     ({@code +}, {@code -}, {@code *}, {@code /}), concatenation
 *                                     ({@code ||}), or explicit type casts ({@code ::type})
 * @param joinKeyPairs                 equi-join column pairs extracted from {@code JOIN ON} and
 *                                     column-to-column {@code WHERE} equalities in this block
 * @param leftJoins                    structural summaries of each {@code LEFT JOIN} in this block
 * @param havingNonAggregateColumns    columns referenced in non-aggregate {@code HAVING} predicates
 * @param groupByColumns               columns explicitly listed in {@code GROUP BY}
 * @param projectedColumns             columns directly referenced in this block's {@code SELECT} list
 * @param orderByItems                 structured {@code ORDER BY} items (direction + {@code NULLS FIRST/LAST})
 * @param scopeFlags                   compact bitmask of per-scope structural signals (see {@code SCOPE_*} constants)
 * @param bareProjectedColumns         columns projected bare (top-level {@code Column} expressions,
 *                                     not wrapped inside arithmetic/functions/CASE) in {@code SELECT}
 * @param havingColumns                all columns referenced anywhere in this block's {@code HAVING}
 *                                     clause (including inside aggregate functions)
 * @param whereFilterColumns           all columns referenced anywhere in this block's {@code WHERE}
 *                                     clause (excluding {@code JOIN ON} and nested subqueries)
 * @since 0.4.0
 */
public record QueryScopeInfo(
        StatementKind kind,
        Set<String> tables,
        Map<String, String> tableInstances,
        Set<ColumnRef> conjunctiveEqualityColumns,
        Set<ColumnRef> conjunctiveFilterColumns,
        Set<String> insertTargetColumns,
        Set<String> insertNullColumns,
        boolean hasExplicitInsertColumns,
        boolean hasOuterJoin,
        Set<ColumnRef> updateTargetColumns,
        Set<ColumnRef> multiValueEqualityColumns,
        Set<ColumnRef> selfReferencingUpdateColumns,
        Set<ColumnRef> conjunctiveLowerBoundColumns,
        Map<ColumnRef, BoundColumnValues> conjunctiveBoundValues,
        Map<String, BoundColumnValues> insertBoundValues,
        Set<FunctionOnColumnRef> nonSargableExprColumns,
        List<JoinKeyPair> joinKeyPairs,
        List<LeftJoinInfo> leftJoins,
        Set<ColumnRef> havingNonAggregateColumns,
        Set<ColumnRef> groupByColumns,
        Set<ColumnRef> projectedColumns,
        List<OrderByItem> orderByItems,
        int scopeFlags,
        Set<ColumnRef> bareProjectedColumns,
        Set<ColumnRef> havingColumns,
        Set<ColumnRef> whereFilterColumns) {

    /** Bitflag: block queries a single base table with no JOINs or non-table FROM items. */
    public static final int SCOPE_SINGLE_BASE_TABLE = 1 << 0;
    /** Bitflag: block specifies {@code SELECT DISTINCT}. */
    public static final int SCOPE_HAS_DISTINCT = 1 << 1;
    /** Bitflag: block specifies PostgreSQL {@code SELECT DISTINCT ON (...)}. */
    public static final int SCOPE_HAS_DISTINCT_ON = 1 << 2;
    /** Bitflag: block projects {@code *} or {@code t.*}. */
    public static final int SCOPE_HAS_SELECT_STAR = 1 << 3;
    /** Bitflag: {@code GROUP BY} uses {@code GROUPING SETS}, {@code ROLLUP}, or {@code CUBE}. */
    public static final int SCOPE_HAS_GROUPING_SETS = 1 << 4;
    /** Bitflag: {@code FROM} contains a derived subquery, table function, or CTE rather than only base tables. */
    public static final int SCOPE_HAS_NON_TABLE_FROM = 1 << 5;
    /** Bitflag: {@code SELECT} list invokes a set-returning function (for example {@code unnest}). */
    public static final int SCOPE_HAS_SRF_IN_SELECT = 1 << 6;
    /** Bitflag: a {@code JOIN ON} clause contains an {@code OR} predicate across tables. */
    public static final int SCOPE_HAS_OR_CROSS_TABLE_JOIN_ON = 1 << 7;
    /** Bitflag: {@code SELECT} list contains {@code COUNT(DISTINCT ...)}. */
    public static final int SCOPE_HAS_COUNT_DISTINCT = 1 << 8;
    /** Bitflag: {@code WHERE} applies a non-strict predicate ({@code COALESCE}/{@code IS NOT DISTINCT FROM}/{@code CASE}) to a {@code LEFT JOIN} right-hand column. */
    public static final int SCOPE_HAS_NON_STRICT_OUTER_WHERE = 1 << 9;
    /** Bitflag: block specifies a {@code LIMIT} or {@code FETCH FIRST} clause. */
    public static final int SCOPE_HAS_LIMIT = 1 << 10;
    /** Bitflag: block specifies an {@code OFFSET} clause. */
    public static final int SCOPE_HAS_OFFSET = 1 << 11;
    /** Bitflag: a single {@code WHERE} {@code OR} expression spans {@code >= 2} distinct table qualifiers in this scope. */
    public static final int SCOPE_HAS_OR_CROSS_TABLE_WHERE = 1 << 12;
    /** Bitflag: block specifies a {@code GROUP BY} clause. */
    public static final int SCOPE_HAS_GROUP_BY = 1 << 13;
    /** Bitflag: block's {@code SELECT} list invokes an aggregate function. */
    public static final int SCOPE_HAS_AGGREGATE_IN_SELECT = 1 << 14;

    public QueryScopeInfo {
        Objects.requireNonNull(kind, "kind");
        tables = tables == null || tables.isEmpty() ? Set.of() : Set.copyOf(tables);
        tableInstances = tableInstances == null || tableInstances.isEmpty() ? Map.of() : Map.copyOf(tableInstances);
        conjunctiveEqualityColumns = conjunctiveEqualityColumns == null || conjunctiveEqualityColumns.isEmpty()
                ? Set.of() : Set.copyOf(conjunctiveEqualityColumns);
        conjunctiveFilterColumns = conjunctiveFilterColumns == null || conjunctiveFilterColumns.isEmpty()
                ? Set.of() : Set.copyOf(conjunctiveFilterColumns);
        insertTargetColumns = insertTargetColumns == null || insertTargetColumns.isEmpty()
                ? Set.of() : Set.copyOf(insertTargetColumns);
        insertNullColumns = insertNullColumns == null || insertNullColumns.isEmpty()
                ? Set.of() : Set.copyOf(insertNullColumns);
        updateTargetColumns = updateTargetColumns == null || updateTargetColumns.isEmpty()
                ? Set.of() : Set.copyOf(updateTargetColumns);
        multiValueEqualityColumns = multiValueEqualityColumns == null || multiValueEqualityColumns.isEmpty()
                ? Set.of() : Set.copyOf(multiValueEqualityColumns);
        selfReferencingUpdateColumns = selfReferencingUpdateColumns == null || selfReferencingUpdateColumns.isEmpty()
                ? Set.of() : Set.copyOf(selfReferencingUpdateColumns);
        conjunctiveLowerBoundColumns = conjunctiveLowerBoundColumns == null || conjunctiveLowerBoundColumns.isEmpty()
                ? Set.of() : Set.copyOf(conjunctiveLowerBoundColumns);
        conjunctiveBoundValues = conjunctiveBoundValues == null || conjunctiveBoundValues.isEmpty()
                ? Map.of() : Map.copyOf(conjunctiveBoundValues);
        insertBoundValues = insertBoundValues == null || insertBoundValues.isEmpty()
                ? Map.of() : Map.copyOf(insertBoundValues);
        nonSargableExprColumns = nonSargableExprColumns == null || nonSargableExprColumns.isEmpty()
                ? Set.of() : Set.copyOf(nonSargableExprColumns);
        joinKeyPairs = joinKeyPairs == null || joinKeyPairs.isEmpty()
                ? List.of() : List.copyOf(joinKeyPairs);
        leftJoins = leftJoins == null || leftJoins.isEmpty()
                ? List.of() : List.copyOf(leftJoins);
        havingNonAggregateColumns = havingNonAggregateColumns == null || havingNonAggregateColumns.isEmpty()
                ? Set.of() : Set.copyOf(havingNonAggregateColumns);
        groupByColumns = groupByColumns == null || groupByColumns.isEmpty()
                ? Set.of() : Set.copyOf(groupByColumns);
        projectedColumns = projectedColumns == null || projectedColumns.isEmpty()
                ? Set.of() : Set.copyOf(projectedColumns);
        orderByItems = orderByItems == null || orderByItems.isEmpty()
                ? List.of() : List.copyOf(orderByItems);
        bareProjectedColumns = bareProjectedColumns == null || bareProjectedColumns.isEmpty()
                ? Set.of() : Set.copyOf(bareProjectedColumns);
        havingColumns = havingColumns == null || havingColumns.isEmpty()
                ? Set.of() : Set.copyOf(havingColumns);
        whereFilterColumns = whereFilterColumns == null || whereFilterColumns.isEmpty()
                ? Set.of() : Set.copyOf(whereFilterColumns);
    }

    /** Backward-compatible 23-arg constructor (v0.6.0-alpha). */
    public QueryScopeInfo(
            StatementKind kind,
            Set<String> tables,
            Map<String, String> tableInstances,
            Set<ColumnRef> conjunctiveEqualityColumns,
            Set<ColumnRef> conjunctiveFilterColumns,
            Set<String> insertTargetColumns,
            Set<String> insertNullColumns,
            boolean hasExplicitInsertColumns,
            boolean hasOuterJoin,
            Set<ColumnRef> updateTargetColumns,
            Set<ColumnRef> multiValueEqualityColumns,
            Set<ColumnRef> selfReferencingUpdateColumns,
            Set<ColumnRef> conjunctiveLowerBoundColumns,
            Map<ColumnRef, BoundColumnValues> conjunctiveBoundValues,
            Map<String, BoundColumnValues> insertBoundValues,
            Set<FunctionOnColumnRef> nonSargableExprColumns,
            List<JoinKeyPair> joinKeyPairs,
            List<LeftJoinInfo> leftJoins,
            Set<ColumnRef> havingNonAggregateColumns,
            Set<ColumnRef> groupByColumns,
            Set<ColumnRef> projectedColumns,
            List<OrderByItem> orderByItems,
            int scopeFlags) {
        this(kind, tables, tableInstances, conjunctiveEqualityColumns, conjunctiveFilterColumns,
                insertTargetColumns, insertNullColumns, hasExplicitInsertColumns, hasOuterJoin,
                updateTargetColumns, multiValueEqualityColumns, selfReferencingUpdateColumns,
                conjunctiveLowerBoundColumns, conjunctiveBoundValues, insertBoundValues,
                nonSargableExprColumns, joinKeyPairs, leftJoins, havingNonAggregateColumns,
                groupByColumns, projectedColumns, orderByItems, scopeFlags,
                projectedColumns, havingNonAggregateColumns, conjunctiveFilterColumns);
    }

    /** Returns {@code true} when all bits in {@code flag} are set on {@link #scopeFlags()}. */
    public boolean hasScopeFlag(int flag) {
        return (scopeFlags & flag) == flag;
    }

    /** Backward-compatible 15-arg constructor (v0.5.0). */
    public QueryScopeInfo(
            StatementKind kind,
            Set<String> tables,
            Map<String, String> tableInstances,
            Set<ColumnRef> conjunctiveEqualityColumns,
            Set<ColumnRef> conjunctiveFilterColumns,
            Set<String> insertTargetColumns,
            Set<String> insertNullColumns,
            boolean hasExplicitInsertColumns,
            boolean hasOuterJoin,
            Set<ColumnRef> updateTargetColumns,
            Set<ColumnRef> multiValueEqualityColumns,
            Set<ColumnRef> selfReferencingUpdateColumns,
            Set<ColumnRef> conjunctiveLowerBoundColumns,
            Map<ColumnRef, BoundColumnValues> conjunctiveBoundValues,
            Map<String, BoundColumnValues> insertBoundValues) {
        this(kind, tables, tableInstances, conjunctiveEqualityColumns, conjunctiveFilterColumns,
                insertTargetColumns, insertNullColumns, hasExplicitInsertColumns, hasOuterJoin,
                updateTargetColumns, multiValueEqualityColumns, selfReferencingUpdateColumns,
                conjunctiveLowerBoundColumns, conjunctiveBoundValues, insertBoundValues,
                Set.of(), List.of(), List.of(), Set.of(), Set.of(), Set.of(), List.of(), 0);
    }

    /** Backward-compatible 13-arg constructor (v0.5.0). */
    public QueryScopeInfo(
            StatementKind kind,
            Set<String> tables,
            Map<String, String> tableInstances,
            Set<ColumnRef> conjunctiveEqualityColumns,
            Set<ColumnRef> conjunctiveFilterColumns,
            Set<String> insertTargetColumns,
            Set<String> insertNullColumns,
            boolean hasExplicitInsertColumns,
            boolean hasOuterJoin,
            Set<ColumnRef> updateTargetColumns,
            Set<ColumnRef> multiValueEqualityColumns,
            Set<ColumnRef> selfReferencingUpdateColumns,
            Set<ColumnRef> conjunctiveLowerBoundColumns) {
        this(kind, tables, tableInstances, conjunctiveEqualityColumns, conjunctiveFilterColumns,
                insertTargetColumns, insertNullColumns, hasExplicitInsertColumns, hasOuterJoin,
                updateTargetColumns, multiValueEqualityColumns, selfReferencingUpdateColumns,
                conjunctiveLowerBoundColumns, Map.of(), Map.of());
    }

    /** Backward-compatible 12-arg constructor. */
    public QueryScopeInfo(
            StatementKind kind,
            Set<String> tables,
            Map<String, String> tableInstances,
            Set<ColumnRef> conjunctiveEqualityColumns,
            Set<ColumnRef> conjunctiveFilterColumns,
            Set<String> insertTargetColumns,
            Set<String> insertNullColumns,
            boolean hasExplicitInsertColumns,
            boolean hasOuterJoin,
            Set<ColumnRef> updateTargetColumns,
            Set<ColumnRef> multiValueEqualityColumns,
            Set<ColumnRef> selfReferencingUpdateColumns) {
        this(kind, tables, tableInstances, conjunctiveEqualityColumns, conjunctiveFilterColumns,
                insertTargetColumns, insertNullColumns, hasExplicitInsertColumns, hasOuterJoin,
                updateTargetColumns, multiValueEqualityColumns, selfReferencingUpdateColumns, Set.of());
    }

    /** Backward-compatible 11-arg constructor. */
    public QueryScopeInfo(
            StatementKind kind,
            Set<String> tables,
            Map<String, String> tableInstances,
            Set<ColumnRef> conjunctiveEqualityColumns,
            Set<ColumnRef> conjunctiveFilterColumns,
            Set<String> insertTargetColumns,
            Set<String> insertNullColumns,
            boolean hasExplicitInsertColumns,
            boolean hasOuterJoin,
            Set<ColumnRef> updateTargetColumns,
            Set<ColumnRef> multiValueEqualityColumns) {
        this(kind, tables, tableInstances, conjunctiveEqualityColumns, conjunctiveFilterColumns,
                insertTargetColumns, insertNullColumns, hasExplicitInsertColumns, hasOuterJoin,
                updateTargetColumns, multiValueEqualityColumns, Set.of(), Set.of());
    }

    /** Backward-compatible 9-arg constructor (v0.4.0). */
    public QueryScopeInfo(
            StatementKind kind,
            Set<String> tables,
            Map<String, String> tableInstances,
            Set<ColumnRef> conjunctiveEqualityColumns,
            Set<ColumnRef> conjunctiveFilterColumns,
            Set<String> insertTargetColumns,
            Set<String> insertNullColumns,
            boolean hasExplicitInsertColumns,
            boolean hasOuterJoin) {
        this(kind, tables, tableInstances, conjunctiveEqualityColumns, conjunctiveFilterColumns,
                insertTargetColumns, insertNullColumns, hasExplicitInsertColumns, hasOuterJoin,
                Set.of(), Set.of(), Set.of(), Set.of());
    }

    /** Backward-compatible 7-arg constructor. */
    public QueryScopeInfo(
            StatementKind kind,
            Set<String> tables,
            Set<ColumnRef> conjunctiveEqualityColumns,
            Set<ColumnRef> conjunctiveFilterColumns,
            Set<String> insertTargetColumns,
            boolean hasExplicitInsertColumns,
            boolean hasOuterJoin) {
        this(kind, tables, Map.of(), conjunctiveEqualityColumns, conjunctiveFilterColumns,
                insertTargetColumns, Set.of(), hasExplicitInsertColumns, hasOuterJoin,
                Set.of(), Set.of(), Set.of(), Set.of());
    }
}
