package io.github.wadiobao.dboptz.sql.api;

import io.github.wadiobao.dboptz.kernel.api.GuardViolation;
import java.sql.SQLException;

/**
 * Thrown before a SQL statement reaches the database when it is blocked.
 *
 * <p>Extends {@link SQLException} so existing JDBC error handling and transaction clean-up keep
 * working, and implements {@link GuardViolation} so multi-database error handlers can inspect
 * blocked operations uniformly across SQL and NoSQL adapters. {@link #getSQLState()} tells why the
 * statement was blocked, see {@link Reason}.
 *
 * <p>Neither the message nor any accessor contains the SQL text or its literal values.
 *
 * @since 0.1.0
 */
public class SqlGuardViolationException extends SQLException implements GuardViolation {

    private static final long serialVersionUID = 1L;

    /** Why a statement was blocked, and the SQLState reported for it. */
    public enum Reason {

        /** A rule found that the statement violates a policy. SQLState {@code SO001}. */
        RULE_VIOLATION("SO001"),

        /**
         * The statement could not be analysed, so it was blocked as a precaution (fail-closed).
         * SQLState {@code SO002}.
         */
        UNPARSEABLE("SO002"),

        /**
         * A security rule or the engine failed while analysing the statement, so it was blocked
         * as a precaution (fail-closed). SQLState {@code SO003}.
         */
        ANALYSIS_ERROR("SO003");

        private final String sqlState;

        Reason(String sqlState) {
            this.sqlState = sqlState;
        }

        /** Returns the SQLState associated with this reason. */
        public String sqlState() {
            return sqlState;
        }
    }

    private final String ruleId;
    private final Reason reason;
    private final String statementId;
    private final String engine;

    /**
     * Creates the exception with default {@code "sql"} engine tag.
     *
     * @param ruleId      the rule that blocked the statement, or {@code "engine"}
     * @param reason      why it was blocked
     * @param statementId short hash identifying the statement, safe to log
     * @param message     description that must not contain the SQL text
     */
    public SqlGuardViolationException(String ruleId, Reason reason, String statementId, String message) {
        this(ruleId, reason, statementId, "sql", message);
    }

    /**
     * Creates the exception with an explicit engine/dialect identifier.
     *
     * @param ruleId      the rule that blocked the statement, or {@code "engine"}
     * @param reason      why it was blocked
     * @param statementId short hash identifying the statement, safe to log
     * @param engine      database engine identifier (e.g. {@code "postgresql"}, {@code "mysql"})
     * @param message     description that must not contain the SQL text
     * @since 0.5.0
     */
    public SqlGuardViolationException(
            String ruleId,
            Reason reason,
            String statementId,
            String engine,
            String message) {
        super(message, reason.sqlState());
        this.ruleId = ruleId;
        this.reason = reason;
        this.statementId = statementId;
        this.engine = (engine == null || engine.isBlank()) ? "sql" : engine;
    }

    @Override
    public String getRuleId() {
        return ruleId;
    }

    /** Returns why the statement was blocked. */
    public Reason getReason() {
        return reason;
    }

    @Override
    public String getStatementId() {
        return statementId;
    }

    @Override
    public String getEngine() {
        return engine;
    }
}
