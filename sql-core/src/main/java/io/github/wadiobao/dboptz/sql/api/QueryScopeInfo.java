package io.github.wadiobao.dboptz.sql.api;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Per-query-block structural summary extracted in a single AST pass for scope-sensitive security
 * rules (such as multi-tenant isolation, optimistic-lock inventory updates, and mandatory
 * {@code INSERT} column guards).
 *
 * <p>Unlike statement-wide flattened sets, each {@link QueryScopeInfo} corresponds to one
 * {@code SELECT}, {@code UPDATE}, {@code DELETE}, {@code INSERT}, or {@code TABLE} block
 * (including individual CTEs and subqueries) so a predicate in an outer query, an {@code OR}
 * branch, a self-join sibling, or a correlated outer alias can never mask an unconstrained table
 * access inside a nested block.
 *
 * @param kind                       statement kind of this block; never {@code null}
 * @param tables                     base tables directly referenced in this block (excluding CTE aliases)
 * @param tableInstances             distinct lexical table occurrences in this block keyed by
 *                                   normalised alias (or normalised table name when unaliased) to
 *                                   raw base table name; distinguishes self-joins ({@code o1}/{@code o2})
 *                                   and cross-schema same-name joins
 * @param conjunctiveEqualityColumns columns constrained by top-level {@code AND} equality against
 *                                   bound literals/parameters ({@code = ?}, {@code = 1}, or
 *                                   non-negated literal/param {@code IN (...)}) in this block,
 *                                   including transitive propagation across {@code INNER JOIN} or
 *                                   conjunctive {@code col = col} equivalences (keyed by lexical
 *                                   instance key when resolved locally; never inherited from outer
 *                                   scopes, {@code OR}, {@code NOT}, or nullable {@code OUTER JOIN})
 * @param conjunctiveFilterColumns   columns constrained by any top-level {@code AND} comparison
 *                                   ({@code =}, {@code >=}, {@code >}, {@code <=}, {@code <},
 *                                   {@code IN}, {@code BETWEEN}) in this block
 * @param insertTargetColumns        explicit target column names in {@code INSERT INTO t (c1, c2)};
 *                                   empty for non-INSERT blocks or column-less {@code INSERT}
 * @param insertNullColumns          explicit {@code INSERT} target columns bound to a literal
 *                                   {@code NULL} in {@code VALUES (...)}
 * @param hasExplicitInsertColumns   {@code true} when an {@code INSERT} explicitly lists target columns
 * @param hasOuterJoin               {@code true} if this block contains a {@code LEFT}, {@code RIGHT},
 *                                   or {@code FULL OUTER JOIN}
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
        boolean hasOuterJoin) {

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
                insertTargetColumns, Set.of(), hasExplicitInsertColumns, hasOuterJoin);
    }
}
