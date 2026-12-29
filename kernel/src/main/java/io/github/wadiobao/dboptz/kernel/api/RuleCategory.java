package io.github.wadiobao.dboptz.kernel.api;

/**
 * Determines how the engine treats a rule when an input cannot be analysed.
 *
 * @since 0.1.0
 */
public enum RuleCategory {

    /**
     * A security rule. When running in {@link Mode#ENFORCE}, a command that cannot be analysed is
     * blocked (fail-closed).
     */
    GUARD,

    /**
     * An advisory rule about performance or style. When a command cannot be analysed the rule is
     * skipped and execution continues (fail-open).
     */
    LINT
}
