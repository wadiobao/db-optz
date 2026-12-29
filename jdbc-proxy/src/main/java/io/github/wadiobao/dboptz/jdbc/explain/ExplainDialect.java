package io.github.wadiobao.dboptz.jdbc.explain;

import io.github.wadiobao.dboptz.sql.api.explain.PlanNode;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;

/**
 * Service Provider Interface (SPI) for executing planner-only {@code EXPLAIN} statements and
 * normalizing vendor-specific plan formats into a dialect-agnostic {@link PlanNode} tree.
 *
 * <p>Implementations MUST NEVER run {@code EXPLAIN ANALYZE} (which actually executes writes or
 * expensive scans).
 *
 * @since 0.5.0
 */
public interface ExplainDialect {

    /** Result of running a single planner-only EXPLAIN request. */
    record ExplainOutcome(Status status, Optional<PlanNode> plan) {

        public enum Status {
            /** Plan was successfully obtained and parsed into {@link PlanNode}. */
            OK,
            /** Parameterised statement skipped safely (e.g. PostgreSQL &lt; 16 without GENERIC_PLAN). */
            SKIPPED_PARAMETERIZED,
            /** EXPLAIN not supported for this database or statement. */
            UNSUPPORTED,
            /** EXPLAIN failed or returned unparseable output. */
            ERROR
        }

        public ExplainOutcome {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(plan, "plan");
        }

        public static ExplainOutcome ok(PlanNode plan) {
            return new ExplainOutcome(Status.OK, Optional.of(Objects.requireNonNull(plan, "plan")));
        }

        public static ExplainOutcome skippedParameterized() {
            return new ExplainOutcome(Status.SKIPPED_PARAMETERIZED, Optional.empty());
        }

        public static ExplainOutcome unsupported() {
            return new ExplainOutcome(Status.UNSUPPORTED, Optional.empty());
        }

        public static ExplainOutcome error() {
            return new ExplainOutcome(Status.ERROR, Optional.empty());
        }
    }

    /** Stable lowercase dialect identifier (e.g. {@code "postgresql"}, {@code "mysql"}). */
    String dialectId();

    /** Discovery priority (higher wins as default fallback when no product name is known). */
    default int priority() {
        return 0;
    }

    /** Returns {@code true} if this dialect handles {@code databaseProductName}. */
    boolean matches(String databaseProductName);

    /**
     * Runs a read-only, planner-only {@code EXPLAIN} on {@code sql} using {@code conn} and returns
     * the normalized {@link PlanNode} tree.
     *
     * @param conn           JDBC connection (already placed in read-only mode if supported)
     * @param sql            original SQL {@code SELECT} statement
     * @param timeoutSeconds query timeout in seconds (at least 1)
     * @return outcome containing the parsed plan or status code
     * @throws SQLException on driver/database error
     */
    ExplainOutcome explain(Connection conn, String sql, int timeoutSeconds) throws SQLException;
}
