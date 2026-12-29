package io.github.wadiobao.dboptz.kernel.api;

import java.time.Instant;
import java.util.Objects;

/**
 * A single observation produced by a {@code db-optz} rule across any supported database engine.
 *
 * <p>Instances are immutable, thread-safe, and guaranteed literal-free: {@link #fingerprint()} is
 * a SHA-256 hash prefix rather than raw query text or parameter values.
 *
 * @param ruleId       stable identifier of the rule; never {@code null}
 * @param severity     how serious the finding is; never {@code null}
 * @param mode         the mode the rule ran in when it produced this finding; never {@code null}
 * @param fingerprint  safe command fingerprint (never raw literals); never {@code null}
 * @param message      short human-readable description; never {@code null}
 * @param suggestion   suggested fix, or {@code null} when none is offered
 * @param rewrittenSql rewritten command when applicable, or {@code null}
 * @param at           when the finding was produced; never {@code null}
 * @param engine       database engine identifier (for example {@code "postgresql"}, {@code "mysql"},
 *                     {@code "redis"}, {@code "mongodb"}, or {@code "sql"}); never {@code null}
 * @since 0.1.0
 */
public record Finding(
        String ruleId,
        Severity severity,
        Mode mode,
        String fingerprint,
        String message,
        String suggestion,
        String rewrittenSql,
        Instant at,
        String engine) {

    /** Default engine tag when a caller does not specify a concrete database dialect. */
    public static final String DEFAULT_ENGINE = "sql";

    public Finding {
        Objects.requireNonNull(ruleId, "ruleId");
        Objects.requireNonNull(severity, "severity");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(fingerprint, "fingerprint");
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(at, "at");
        engine = (engine == null || engine.isBlank()) ? DEFAULT_ENGINE : engine;
    }

    /** Convenience constructor defaulting {@link #engine()} to {@value #DEFAULT_ENGINE}. */
    public Finding(
            String ruleId,
            Severity severity,
            Mode mode,
            String fingerprint,
            String message,
            String suggestion,
            String rewrittenSql,
            Instant at) {
        this(ruleId, severity, mode, fingerprint, message, suggestion, rewrittenSql, at, DEFAULT_ENGINE);
    }
}
