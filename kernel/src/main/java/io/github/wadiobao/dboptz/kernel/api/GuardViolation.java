package io.github.wadiobao.dboptz.kernel.api;

/**
 * Common contract implemented by database-specific guard violation exceptions (such as JDBC
 * {@code SqlGuardViolationException}, MongoDB, or Redis guard exceptions) so API error handlers
 * can inspect blocked operations uniformly across all engines.
 *
 * @since 0.5.0
 */
public interface GuardViolation {

    /** Stable ID of the rule that blocked execution (e.g. {@code GUARD_TENANT_ISOLATION}). */
    String getRuleId();

    /** Safe SHA-256 fingerprint prefix of the blocked command (never contains user literals). */
    String getStatementId();

    /** Database engine identifier (e.g. {@code postgresql}, {@code mysql}, {@code redis}, {@code mongodb}). */
    default String getEngine() {
        return "sql";
    }

    /** Human-readable violation explanation without user literals. */
    String getMessage();
}
