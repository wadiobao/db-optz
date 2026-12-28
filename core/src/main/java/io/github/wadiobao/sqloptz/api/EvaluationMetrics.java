package io.github.wadiobao.sqloptz.api;

/**
 * Lightweight callback for recording statement evaluation outcomes ({@code allowed} vs
 * {@code blocked}), parser failures, and escape-hatch bypasses without coupling
 * {@link io.github.wadiobao.sqloptz.engine.RuleEngine} to a specific metrics library.
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface EvaluationMetrics {

    /** Shared no-op implementation. */
    EvaluationMetrics NOOP = allowed -> {
    };

    /**
     * Records whether an evaluated statement was allowed or blocked.
     *
     * @param allowed {@code true} if allowed, {@code false} if blocked
     */
    void recordEvaluation(boolean allowed);

    /**
     * Records a statement that could not be parsed or analysed (e.g. {@link ParseStatus#FAILED},
     * {@link ParseStatus#TIMEOUT}, {@link ParseStatus#TOO_LONG}).
     *
     * @param status parse status; never {@code null}
     * @since 0.2.0
     */
    default void recordParseFailure(ParseStatus status) {
    }

    /**
     * Records an escape-hatch or kill-switch bypass event.
     *
     * @param scope bypass scope identifier (for example {@code all}, {@code rule}, {@code kill_switch})
     * @since 0.2.0
     */
    default void recordBypass(String scope) {
    }
}
