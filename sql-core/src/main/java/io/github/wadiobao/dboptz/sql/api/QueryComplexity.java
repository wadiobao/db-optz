package io.github.wadiobao.dboptz.sql.api;

import java.util.Set;

/**
 * Compact structural complexity and row-locking summary of a parsed SQL statement, extracted in
 * the same single AST pass for AI/Text-to-SQL sandbox budgets, e-commerce lock guards, and
 * healthcare/fintech bulk-export limits.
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
 *                                    functions capable of CPU/RAM DoS in untrusted sandboxes
 * @param setOperationCount           number of set operations ({@code UNION}, {@code UNION ALL},
 *                                    {@code INTERSECT}, {@code EXCEPT}) across the statement
 * @param invokedFunctions            lowercase names of SQL functions invoked in the statement
 *                                    (bounded set for dialect-aware function blocking)
 * @param hasDynamicOrUnboundedOffset {@code true} if any {@code OFFSET} uses a non-literal
 *                                    expression (arithmetic, parenthesised, cast, named parameter,
 *                                    or subquery) whose numeric value cannot be verified statically
 * @param invokedFunctionsOverflow    {@code true} if the statement invoked more distinct functions
 *                                    than the bounded {@code invokedFunctions} cap (fail-closed
 *                                    signal for AI sandboxes)
 * @param unionDistinctCount          number of deduplicating {@code UNION} (non-{@code ALL}) operations
 * @param correlatedSubqueryCount     number of scalar subqueries in {@code SELECT} lists referencing outer aliases
 * @param materializedCteCount        number of CTE definitions explicitly marked {@code AS MATERIALIZED}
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
        boolean hasAmplifyingFunction,
        int setOperationCount,
        Set<String> invokedFunctions,
        boolean hasDynamicOrUnboundedOffset,
        boolean invokedFunctionsOverflow,
        int unionDistinctCount,
        int correlatedSubqueryCount,
        int materializedCteCount) {

    public QueryComplexity {
        invokedFunctions = invokedFunctions == null || invokedFunctions.isEmpty()
                ? Set.of() : Set.copyOf(invokedFunctions);
    }

    /** Neutral complexity summary for non-SELECT or empty statements. */
    public static final QueryComplexity EMPTY = new QueryComplexity(
            null, false, null, false, false, 0, false, 0, 0, false, false, false, false, 0,
            Set.of(), false, false, 0, 0, 0);

    /** Backward-compatible 17-arg constructor (v0.5.0). */
    public QueryComplexity(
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
            boolean hasAmplifyingFunction,
            int setOperationCount,
            Set<String> invokedFunctions,
            boolean hasDynamicOrUnboundedOffset,
            boolean invokedFunctionsOverflow) {
        this(maxLimit, hasParameterizedLimit, outerLimit, outerHasParameterizedLimit,
                hasUnboundedOrDynamicLimit, joinCount, hasCartesianJoin, maxSubqueryDepth,
                cteCount, hasRecursiveCte, hasRowLock, hasNowaitOrSkipLocked,
                hasAmplifyingFunction, setOperationCount, invokedFunctions,
                hasDynamicOrUnboundedOffset, invokedFunctionsOverflow, 0, 0, 0);
    }

    /** Backward-compatible 16-arg constructor (v0.5.0). */
    public QueryComplexity(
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
            boolean hasAmplifyingFunction,
            int setOperationCount,
            Set<String> invokedFunctions,
            boolean hasDynamicOrUnboundedOffset) {
        this(maxLimit, hasParameterizedLimit, outerLimit, outerHasParameterizedLimit,
                hasUnboundedOrDynamicLimit, joinCount, hasCartesianJoin, maxSubqueryDepth,
                cteCount, hasRecursiveCte, hasRowLock, hasNowaitOrSkipLocked,
                hasAmplifyingFunction, setOperationCount, invokedFunctions,
                hasDynamicOrUnboundedOffset, false);
    }

    /** Backward-compatible 15-arg constructor (v0.5.0). */
    public QueryComplexity(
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
            boolean hasAmplifyingFunction,
            int setOperationCount,
            Set<String> invokedFunctions) {
        this(maxLimit, hasParameterizedLimit, outerLimit, outerHasParameterizedLimit,
                hasUnboundedOrDynamicLimit, joinCount, hasCartesianJoin, maxSubqueryDepth,
                cteCount, hasRecursiveCte, hasRowLock, hasNowaitOrSkipLocked,
                hasAmplifyingFunction, setOperationCount, invokedFunctions, false, false);
    }

    /** Backward-compatible 13-arg constructor (v0.4.0). */
    public QueryComplexity(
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
        this(maxLimit, hasParameterizedLimit, outerLimit, outerHasParameterizedLimit,
                hasUnboundedOrDynamicLimit, joinCount, hasCartesianJoin, maxSubqueryDepth,
                cteCount, hasRecursiveCte, hasRowLock, hasNowaitOrSkipLocked,
                hasAmplifyingFunction, 0, Set.of(), false, false);
    }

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
                hasRowLock, hasNowaitOrSkipLocked, false, 0, Set.of(), false, false);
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
                && !hasAmplifyingFunction
                && setOperationCount == 0
                && invokedFunctions.isEmpty()
                && !hasDynamicOrUnboundedOffset
                && !invokedFunctionsOverflow
                && unionDistinctCount == 0
                && correlatedSubqueryCount == 0
                && materializedCteCount == 0;
    }
}
