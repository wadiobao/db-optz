package io.github.wadiobao.sqloptz.api;

import java.util.Objects;
import java.util.Set;

/**
 * Per-query-block structural summary extracted in a single AST pass for scope-sensitive security
 * rules (such as multi-tenant isolation, optimistic-lock inventory updates, and mandatory
 * {@code INSERT} column guards).
 *
 * <p>Unlike statement-wide flattened sets, each {@link QueryScopeInfo} corresponds to one
 * {@code SELECT}, {@code UPDATE}, {@code DELETE}, or {@code INSERT} block (including individual
 * CTEs and subqueries) so a predicate in an outer query or an {@code OR} branch can never mask an
 * unconstrained table read inside a nested block.
 *
 * @param kind                       statement kind of this block; never {@code null}
 * @param tables                     base tables directly referenced in this block (excluding CTE aliases)
 * @param conjunctiveEqualityColumns columns constrained by top-level {@code AND} equality
 *                                   ({@code =} or non-negated {@code IN (...)}) predicates in this
 *                                   block, including transitive propagation across {@code INNER JOIN}
 *                                   equivalences (never under {@code OR}, {@code NOT}, or nullable
 *                                   {@code OUTER JOIN} sides)
 * @param conjunctiveFilterColumns   columns constrained by any top-level {@code AND} comparison
 *                                   ({@code =}, {@code >=}, {@code >}, {@code <=}, {@code <},
 *                                   {@code IN}, {@code BETWEEN}) in this block
 * @param insertTargetColumns        explicit target column names in {@code INSERT INTO t (c1, c2)};
 *                                   empty for non-INSERT blocks or column-less {@code INSERT}
 * @param hasExplicitInsertColumns   {@code true} when an {@code INSERT} explicitly lists target columns
 * @param hasOuterJoin               {@code true} if this block contains a {@code LEFT}, {@code RIGHT},
 *                                   or {@code FULL OUTER JOIN}
 * @since 0.4.0
 */
public record QueryScopeInfo(
        StatementKind kind,
        Set<String> tables,
        Set<ColumnRef> conjunctiveEqualityColumns,
        Set<ColumnRef> conjunctiveFilterColumns,
        Set<String> insertTargetColumns,
        boolean hasExplicitInsertColumns,
        boolean hasOuterJoin) {

    public QueryScopeInfo {
        Objects.requireNonNull(kind, "kind");
        tables = tables == null ? Set.of() : Set.copyOf(tables);
        conjunctiveEqualityColumns = conjunctiveEqualityColumns == null
                ? Set.of() : Set.copyOf(conjunctiveEqualityColumns);
        conjunctiveFilterColumns = conjunctiveFilterColumns == null
                ? Set.of() : Set.copyOf(conjunctiveFilterColumns);
        insertTargetColumns = insertTargetColumns == null
                ? Set.of() : Set.copyOf(insertTargetColumns);
    }
}
