package io.github.wadiobao.dboptz.sql.api;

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
        Map<String, BoundColumnValues> insertBoundValues) {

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
