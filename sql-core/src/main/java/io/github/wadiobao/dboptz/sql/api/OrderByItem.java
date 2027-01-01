package io.github.wadiobao.dboptz.sql.api;

import java.util.Objects;

/**
 * Structured {@code ORDER BY} key item capturing table qualifier, column name, sort direction, and
 * explicit {@code NULLS FIRST}/{@code NULLS LAST} ordering.
 *
 * <p>Enables index-direction matching against {@code pg_index.indoption} without false positives
 * on single-column descending scans (which PostgreSQL serves via free backward B-tree scans).
 *
 * @param table      resolved base table or alias qualifier, or {@code null} when unqualified
 * @param column     normalised lowercase column name; never {@code null}
 * @param descending {@code true} when explicitly ordered {@code DESC}
 * @param nullsOrder explicit null ordering, or {@link NullsOrder#DEFAULT} when omitted
 * @since 0.6.0
 */
public record OrderByItem(
        String table,
        String column,
        boolean descending,
        NullsOrder nullsOrder) {

    /** Null ordering clause on an {@code ORDER BY} expression. */
    public enum NullsOrder {
        DEFAULT,
        FIRST,
        LAST
    }

    public OrderByItem {
        Objects.requireNonNull(column, "column");
        nullsOrder = nullsOrder == null ? NullsOrder.DEFAULT : nullsOrder;
    }
}
