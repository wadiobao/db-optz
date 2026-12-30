package io.github.wadiobao.dboptz.mongo.api;

import io.github.wadiobao.dboptz.kernel.api.GuardViolation;
import java.util.Objects;

/**
 * Unchecked exception thrown when a MongoDB {@code GUARD} rule blocks an operation in
 * {@code ENFORCE} mode.
 *
 * <p>Implements {@link GuardViolation} with {@link #getEngine()} returning {@code "mongodb"} so
 * cross-engine exception handlers inspect SQL and MongoDB violations uniformly without ever
 * exposing user BSON literals.
 *
 * @since 0.5.0
 */
public final class MongoGuardViolationException extends RuntimeException implements GuardViolation {

    /** Engine identifier reported on blocked MongoDB operations. */
    public static final String ENGINE = "mongodb";

    private final String ruleId;
    private final String statementId;

    /**
     * Creates a new guard violation exception.
     *
     * @param ruleId      stable rule identifier that blocked execution
     * @param statementId safe SHA-256 BSON shape fingerprint (never contains user literals)
     * @param message     human-readable violation explanation without user literals
     */
    public MongoGuardViolationException(String ruleId, String statementId, String message) {
        super(sanitize(Objects.requireNonNull(message, "message")));
        this.ruleId = Objects.requireNonNull(ruleId, "ruleId");
        this.statementId = Objects.requireNonNull(statementId, "statementId");
    }

    private static String sanitize(String raw) {
        StringBuilder sb = null;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') {
                if (sb == null) {
                    sb = new StringBuilder(raw.length());
                    sb.append(raw, 0, i);
                }
                sb.append(' ');
            } else if (sb != null) {
                sb.append(c);
            }
        }
        return sb != null ? sb.toString() : raw;
    }

    @Override
    public String getRuleId() {
        return ruleId;
    }

    @Override
    public String getStatementId() {
        return statementId;
    }

    @Override
    public String getEngine() {
        return ENGINE;
    }
}
