package io.github.wadiobao.dboptz.sql.api;

/**
 * Literal-free reference to a {@code col NOT IN (SELECT sub_col FROM sub_tbl ...)} predicate.
 *
 * <p>PostgreSQL's 3-valued logic returns zero rows whenever the subquery yields a single {@code NULL},
 * and prevents transforming the predicate into a fast {@code Hash Anti Join} unless both sides are
 * proven non-null.
 *
 * @param lhs                     left-hand column reference, or {@code null} when the LHS is a complex expression
 * @param subqueryTable           resolved base table name in the subquery's {@code FROM} clause, or {@code null}
 * @param subqueryColumn          normalised lowercase projected column name of the subquery, or {@code null}
 * @param subqueryHasNotNullGuard {@code true} when the subquery explicitly filters {@code sub_col IS NOT NULL}
 * @since 0.6.0
 */
public record NotInSubqueryRef(
        ColumnRef lhs,
        String subqueryTable,
        String subqueryColumn,
        boolean subqueryHasNotNullGuard) {
}
