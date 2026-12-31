package io.github.wadiobao.dboptz.sql.api;

import java.util.List;
import java.util.Objects;

/**
 * Literal-free structural summary of one {@code LEFT JOIN} target within a {@link QueryScopeInfo}.
 *
 * <p>Used by optimizer rules to identify multi-1:N fan-out joins, redundant {@code COUNT(DISTINCT)}
 * outer joins, unused {@code LEFT JOIN}s, and non-strict outer-join filter pushdown blockers.
 *
 * @param rightInstanceKey normalised alias or table instance key of the right-hand joined relation; never {@code null}
 * @param rightTable       resolved base table name when joining a real table, or {@code null} for subqueries/CTEs
 * @param onKeyPairs       equi-join column pairs appearing in this {@code LEFT JOIN}'s {@code ON} clause; never {@code null}
 * @param hasBoundOnFilter {@code true} if the {@code ON} clause also filters the right table against a literal or parameter
 * @since 0.6.0
 */
public record LeftJoinInfo(
        String rightInstanceKey,
        String rightTable,
        List<JoinKeyPair> onKeyPairs,
        boolean hasBoundOnFilter) {

    public LeftJoinInfo {
        Objects.requireNonNull(rightInstanceKey, "rightInstanceKey");
        onKeyPairs = onKeyPairs == null || onKeyPairs.isEmpty() ? List.of() : List.copyOf(onKeyPairs);
    }
}
