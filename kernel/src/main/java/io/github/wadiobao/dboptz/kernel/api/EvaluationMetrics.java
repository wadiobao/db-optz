package io.github.wadiobao.dboptz.kernel.api;

/**
 * Lightweight callback for recording evaluation outcomes ({@code allowed} vs {@code blocked}),
 * parse failures, and escape-hatch bypasses without coupling the kernel to a specific metrics
 * library.
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface EvaluationMetrics {

    /** Shared no-op implementation. */
    EvaluationMetrics NOOP = allowed -> {
    };

    /** Records whether an evaluated command was allowed or blocked. */
    void recordEvaluation(boolean allowed);

    /** Records a command that could not be parsed or analysed. */
    default void recordParseFailure(ParseStatus status) {
    }

    /** Records an escape-hatch or kill-switch bypass event (e.g. {@code all}, {@code rule}, {@code kill_switch}). */
    default void recordBypass(String scope) {
    }
}
