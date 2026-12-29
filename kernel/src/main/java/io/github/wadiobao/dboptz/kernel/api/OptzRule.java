package io.github.wadiobao.dboptz.kernel.api;

/**
 * Common descriptor shared by all {@code db-optz} rules across relational SQL and NoSQL adapters.
 *
 * @since 0.5.0
 */
public interface OptzRule {

    /**
     * Stable identifier of the rule, for example {@code "GUARD_WRITE_WITHOUT_WHERE"} or
     * {@code "REDIS_GUARD_DANGEROUS_COMMANDS"}.
     *
     * @return non-null, non-blank rule identifier
     */
    String id();

    /**
     * Whether this rule is a fail-closed {@link RuleCategory#GUARD} or fail-open
     * {@link RuleCategory#LINT}.
     *
     * @return non-null rule category
     */
    RuleCategory category();

    /**
     * Deterministic evaluation order (lower runs first).
     *
     * @return integer order
     */
    default int order() {
        return 100;
    }
}
