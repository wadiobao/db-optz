package io.github.wadiobao.dboptz.sql.api;

import java.util.Objects;

/**
 * Literal-free column equality pair extracted from a {@code JOIN ON} or {@code WHERE} clause
 * (for example {@code o.user_id = u.id}).
 *
 * <p>Unlike tenant-propagation equality edges (which require matching column names), this record
 * captures arbitrary join key pairs so optimizer rules can detect cross-family JOIN type
 * mismatches and 1:1 foreign-key relationships without re-parsing SQL.
 *
 * @param left      left-hand column reference (qualifier resolved to scope instance key or base table); never {@code null}
 * @param right     right-hand column reference (qualifier resolved to scope instance key or base table); never {@code null}
 * @param outerJoin {@code true} if extracted from a {@code LEFT}, {@code RIGHT}, or {@code FULL OUTER JOIN ON} clause
 * @since 0.6.0
 */
public record JoinKeyPair(ColumnRef left, ColumnRef right, boolean outerJoin) {

    public JoinKeyPair {
        Objects.requireNonNull(left, "left");
        Objects.requireNonNull(right, "right");
    }
}
