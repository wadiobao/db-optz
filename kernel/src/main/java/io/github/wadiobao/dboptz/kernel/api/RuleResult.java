package io.github.wadiobao.dboptz.kernel.api;

import java.util.Objects;

/**
 * Outcome of running one rule against one database statement or command.
 *
 * <p>A rule only <em>detects</em>. What happens next depends on the {@link Mode} the rule runs in.
 *
 * @since 0.1.0
 */
public sealed interface RuleResult permits RuleResult.Pass, RuleResult.Detected {

    /** The shared {@link Pass} instance. */
    RuleResult PASS = new Pass();

    /** Returns the result meaning "nothing to report". */
    static RuleResult pass() {
        return PASS;
    }

    /** Reports a problem without asking for the command to be blocked. */
    static RuleResult report(Severity severity, String message, String suggestion) {
        return new Detected(severity, message, suggestion, false);
    }

    /** Reports an {@link Severity#ERROR} and requests blocking when running in {@link Mode#ENFORCE}. */
    static RuleResult block(String message) {
        return block(message, null);
    }

    /** Same as {@link #block(String)}, with a suggested fix. */
    static RuleResult block(String message, String suggestion) {
        return new Detected(Severity.ERROR, message, suggestion, true);
    }

    /** Nothing to report. */
    record Pass() implements RuleResult {
    }

    /**
     * A problem was detected.
     *
     * @param severity   how serious it is; never {@code null}
     * @param message    description; never {@code null}
     * @param suggestion suggested fix, or {@code null}
     * @param blocking   {@code true} if the rule asks for execution to be blocked
     */
    record Detected(Severity severity, String message, String suggestion, boolean blocking)
            implements RuleResult {
        public Detected {
            Objects.requireNonNull(severity, "severity");
            Objects.requireNonNull(message, "message");
        }
    }
}
