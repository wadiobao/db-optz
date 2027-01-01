package io.github.wadiobao.dboptz.sql.api.rewrite;

/**
 * Controls which provably-safe SQL rewrites are permitted by a {@link SqlRewriter}.
 *
 * @param expandSelectStar                expand {@code SELECT *} and {@code SELECT alias.*} using
 *                                        ordered table metadata when unambiguous
 * @param rewriteNotInToNotExists         rewrite {@code x NOT IN (SELECT y FROM ...)} to
 *                                        {@code NOT EXISTS (...)} only when both {@code x} and
 *                                        {@code y} are proven {@code NOT NULL} in {@code SchemaMetadata}
 * @param collapseOrToIn                  collapse {@code col = v1 OR col = v2 ...} chains on the same
 *                                        column against constants or {@code ?} placeholders into
 *                                        {@code col IN (v1, v2, ...)}
 * @param stripRedundantSubqueryOrderBy   remove {@code ORDER BY} inside subqueries that have no
 *                                        {@code LIMIT}/{@code OFFSET}/{@code FETCH} or
 *                                        {@code DISTINCT}/{@code DISTINCT ON} when safe
 * @param rewriteScalarCountToExists      rewrite scalar {@code (SELECT COUNT(*) FROM ...) > 0} /
 *                                        {@code = 0} (without {@code GROUP BY}/{@code HAVING}) into
 *                                        {@code [NOT] EXISTS (SELECT 1 FROM ...)}
 * @param eliminateNotNullCoalesce        eliminate {@code COALESCE(col, fallback...)} to {@code col}
 *                                        when {@code col} is proven {@code NOT NULL}, outside the
 *                                        nullable side of any outer join, and fallbacks contain no
 *                                        JDBC {@code ?} placeholders or type-widening expressions
 * @param rewriteSargableDateFunc         rewrite {@code EXTRACT(YEAR FROM d) = YYYY} and
 *                                        {@code DATE_TRUNC('day'|'month'|'year', d) = literal} into
 *                                        sargable half-open range predicates strictly on {@code date}
 *                                        or {@code timestamp without time zone} (never {@code timestamptz})
 * @param eliminateRedundantDistinct      eliminate {@code SELECT DISTINCT} when projected columns
 *                                        cover a guaranteed-unique {@code PRIMARY KEY} or
 *                                        non-null / {@code NULLS NOT DISTINCT} {@code UNIQUE} key
 *                                        across a single table or 1:1/N:1 unique equi-join chain
 * @param rewriteDisjointUnionToUnionAll  rewrite {@code UNION} to {@code UNION ALL} when both
 *                                        intra-branch uniqueness and inter-branch disjointness are
 *                                        mathematically proven
 * @param pushdownHavingToWhere           push literal-only non-aggregate {@code HAVING} conjuncts
 *                                        referencing plain {@code GROUP BY} columns into {@code WHERE}
 *                                        (never on {@code GROUPING SETS}/{@code ROLLUP}/{@code CUBE})
 * @param rewriteLeftJoinToInnerJoin      convert {@code LEFT JOIN} to {@code INNER JOIN} when a
 *                                        top-level {@code AND} predicate in {@code WHERE} strictly
 *                                        rejects {@code NULL} on the right-hand table
 * @since 0.1.0
 */
public record RewriteOptions(
        boolean expandSelectStar,
        boolean rewriteNotInToNotExists,
        boolean collapseOrToIn,
        boolean stripRedundantSubqueryOrderBy,
        boolean rewriteScalarCountToExists,
        boolean eliminateNotNullCoalesce,
        boolean rewriteSargableDateFunc,
        boolean eliminateRedundantDistinct,
        boolean rewriteDisjointUnionToUnionAll,
        boolean pushdownHavingToWhere,
        boolean rewriteLeftJoinToInnerJoin) {

    /** Backward-compatible 4-arg constructor (v0.3.0). */
    public RewriteOptions(
            boolean expandSelectStar,
            boolean rewriteNotInToNotExists,
            boolean collapseOrToIn,
            boolean stripRedundantSubqueryOrderBy) {
        this(expandSelectStar, rewriteNotInToNotExists, collapseOrToIn, stripRedundantSubqueryOrderBy,
                false, false, false, false, false, false, false);
    }

    /** Backward-compatible 2-arg constructor (v0.1.0). */
    public RewriteOptions(boolean expandSelectStar, boolean rewriteNotInToNotExists) {
        this(expandSelectStar, rewriteNotInToNotExists, false, false,
                false, false, false, false, false, false, false);
    }

    /** Enables all provably-safe rewrites. */
    public static RewriteOptions allSafe() {
        return new RewriteOptions(true, true, true, true, true, true, true, true, true, true, true);
    }

    /** Enables only {@code SELECT *} expansion. */
    public static RewriteOptions selectStarOnly() {
        return new RewriteOptions(true, false, false, false, false, false, false, false, false, false, false);
    }

    /**
     * Tells whether at least one rewrite option is enabled.
     *
     * @return {@code true} if any rewrite flag is {@code true}
     * @since 0.6.0
     */
    public boolean anyEnabled() {
        return expandSelectStar
                || rewriteNotInToNotExists
                || collapseOrToIn
                || stripRedundantSubqueryOrderBy
                || rewriteScalarCountToExists
                || eliminateNotNullCoalesce
                || rewriteSargableDateFunc
                || eliminateRedundantDistinct
                || rewriteDisjointUnionToUnionAll
                || pushdownHavingToWhere
                || rewriteLeftJoinToInnerJoin;
    }
}
