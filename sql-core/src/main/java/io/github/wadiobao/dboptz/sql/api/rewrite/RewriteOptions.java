package io.github.wadiobao.dboptz.sql.api.rewrite;

/**
 * Controls which provably-safe SQL rewrites are permitted by a {@link SqlRewriter}.
 *
 * @param expandSelectStar             expand {@code SELECT *} and {@code SELECT alias.*} using
 *                                     ordered table metadata when unambiguous
 * @param rewriteNotInToNotExists      rewrite {@code x NOT IN (SELECT y FROM ...)} to
 *                                     {@code NOT EXISTS (...)} only when both {@code x} and
 *                                     {@code y} are proven {@code NOT NULL} in {@code SchemaMetadata}
 * @param collapseOrToIn               collapse {@code col = v1 OR col = v2 ...} chains on the same
 *                                     column against constants or {@code ?} placeholders into
 *                                     {@code col IN (v1, v2, ...)}
 * @param stripRedundantSubqueryOrderBy remove {@code ORDER BY} inside subqueries that have no
 *                                     {@code LIMIT}/{@code OFFSET}/{@code FETCH} or
 *                                     {@code DISTINCT}/{@code DISTINCT ON} when safe
 * @since 0.1.0
 */
public record RewriteOptions(
        boolean expandSelectStar,
        boolean rewriteNotInToNotExists,
        boolean collapseOrToIn,
        boolean stripRedundantSubqueryOrderBy) {

    /** Backward-compatible 2-arg constructor (v0.1.0). */
    public RewriteOptions(boolean expandSelectStar, boolean rewriteNotInToNotExists) {
        this(expandSelectStar, rewriteNotInToNotExists, false, false);
    }

    /** Enables all provably-safe rewrites. */
    public static RewriteOptions allSafe() {
        return new RewriteOptions(true, true, true, true);
    }

    /** Enables only {@code SELECT *} expansion. */
    public static RewriteOptions selectStarOnly() {
        return new RewriteOptions(true, false, false, false);
    }
}
