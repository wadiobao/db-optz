package io.github.wadiobao.dboptz.sql.api;

/**
 * Compact structural complexity and row-locking summary of a parsed SQL statement, extracted in
 * the same single AST pass for AI/Text-to-SQL sandbox budgets, e-commerce lock guards, and
 * healthcare bulk-export limits.
 *
 * @param maxLimit                    largest literal {@code LIMIT} / {@code FETCH FIRST} row count found
 *                                    anywhere in the statement, or {@code null} when absent/parameterised
 * @param hasParameterizedLimit       {@code true} if any {@code LIMIT} / {@code FETCH} uses a {@code ?}
 *                                    placeholder
 * @param outerLimit                  literal {@code LIMIT} / {@code FETCH FIRST} row count on the
 *                                    outermost {@code SELECT} only (never populated from subqueries),
 *                                    or {@code null} if absent, parameterised, or unbounded/dynamic
 * @param outerHasParameterizedLimit  {@code true} if the outermost {@code SELECT} uses {@code LIMIT ?}
 *                                    / {@code FETCH FIRST ?}
 * @param hasUnboundedOrDynamicLimit  {@code true} if any {@code LIMIT ALL}, {@code LIMIT NULL},
 *                                    {@code PERCENT}, {@code WITH TIES}, or dynamic non-literal
 *                                    {@code LIMIT} expression appears
 * @param joinCount                   total number of {@code JOIN} clauses across the statement
 * @param hasCartesianJoin            {@code true} if any {@code CROSS JOIN}, comma-join ({@code FROM a, b}),
 *                                    non-natural {@code JOIN} without {@code ON}/{@code USING}, or
 *                                    tautological {@code JOIN ON 1 = 1} / {@code ON true} appears
 * @param maxSubqueryDepth            maximum nesting depth of subqueries ({@code 0} for flat queries)
 * @param cteCount                    number of {@code WITH} CTE definitions in the statement
 * @param hasRecursiveCte             {@code true} if {@code WITH RECURSIVE} is used
 * @param hasRowLock                  {@code true} if {@code FOR UPDATE} / {@code FOR SHARE} row locking is used
 * @param hasNowaitOrSkipLocked       {@code true} if row locking specifies {@code NOWAIT} or {@code SKIP LOCKED}
 * @param hasAmplifyingFunction       {@code true} if the statement invokes set-returning or memory-amplifying
 *                                    functions ({@code generate_series}, {@code unnest}, {@code repeat},
 *                                    {@code lpad}, {@code rpad}) capable of CPU/RAM DoS in untrusted sandboxes
 * @since 0.4.0
 */
public record QueryComplexity(
        Long maxLimit,
        boolean hasParameterizedLimit,
        Long outerLimit,
        boolean outerHasParameterizedLimit,
        boolean hasUnboundedOrDynamicLimit,
        int joinCount,
        boolean hasCartesianJoin,
        int maxSubqueryDepth,
        int cteCount,
        boolean hasRecursiveCte,
        boolean hasRowLock,
        boolean hasNowaitOrSkipLocked,
        boolean hasAmplifyingFunction) {

    /** Neutral complexity summary for non-SELECT or empty statements. */
    public static final QueryComplexity EMPTY = new QueryComplexity(
            null, false, null, false, false, 0, false, 0, 0, false, false, false, false);

    /** Backward-compatible 9-arg constructor. */
    public QueryComplexity(
            Long maxLimit,
            boolean hasParameterizedLimit,
            int joinCount,
            boolean hasCartesianJoin,
            int maxSubqueryDepth,
            int cteCount,
            boolean hasRecursiveCte,
            boolean hasRowLock,
            boolean hasNowaitOrSkipLocked) {
        this(maxLimit, hasParameterizedLimit, maxLimit, hasParameterizedLimit, false,
                joinCount, hasCartesianJoin, maxSubqueryDepth, cteCount, hasRecursiveCte,
                hasRowLock, hasNowaitOrSkipLocked, false);
    }

    /** Returns {@code true} if every field matches {@link #EMPTY}. */
    public boolean isEmpty() {
        return maxLimit == null
                && !hasParameterizedLimit
                && outerLimit == null
                && !outerHasParameterizedLimit
                && !hasUnboundedOrDynamicLimit
                && joinCount == 0
                && !hasCartesianJoin
                && maxSubqueryDepth == 0
                && cteCount == 0
                && !hasRecursiveCte
                && !hasRowLock
                && !hasNowaitOrSkipLocked
                && !hasAmplifyingFunction;
    }
}
