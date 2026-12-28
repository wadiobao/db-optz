package io.github.wadiobao.sqloptz.api;

/**
 * Compact structural complexity and row-locking summary of a parsed SQL statement, extracted in
 * the same single AST pass for AI/Text-to-SQL sandbox budgets, e-commerce lock guards, and
 * healthcare bulk-export limits.
 *
 * @param maxLimit              largest literal {@code LIMIT} / {@code FETCH FIRST} row count found,
 *                              or {@code null} when absent or parameterised only
 * @param hasParameterizedLimit {@code true} if any {@code LIMIT} / {@code FETCH} uses a {@code ?}
 *                              placeholder
 * @param joinCount             total number of {@code JOIN} clauses across the statement
 * @param hasCartesianJoin      {@code true} if any {@code CROSS JOIN}, comma-join ({@code FROM a, b}),
 *                              or non-natural {@code JOIN} without {@code ON}/{@code USING} appears
 * @param maxSubqueryDepth      maximum nesting depth of subqueries ({@code 0} for flat queries)
 * @param cteCount              number of {@code WITH} CTE definitions in the statement
 * @param hasRecursiveCte       {@code true} if {@code WITH RECURSIVE} is used
 * @param hasRowLock            {@code true} if {@code FOR UPDATE} / {@code FOR SHARE} row locking is used
 * @param hasNowaitOrSkipLocked {@code true} if row locking specifies {@code NOWAIT} or {@code SKIP LOCKED}
 * @since 0.4.0
 */
public record QueryComplexity(
        Long maxLimit,
        boolean hasParameterizedLimit,
        int joinCount,
        boolean hasCartesianJoin,
        int maxSubqueryDepth,
        int cteCount,
        boolean hasRecursiveCte,
        boolean hasRowLock,
        boolean hasNowaitOrSkipLocked) {

    /** Neutral complexity summary for non-SELECT or empty statements. */
    public static final QueryComplexity EMPTY =
            new QueryComplexity(null, false, 0, false, 0, 0, false, false, false);
}
