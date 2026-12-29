package io.github.wadiobao.dboptz.sql.api;

import java.time.Duration;
import java.util.Objects;

/**
 * Configuration for JDBC connection-level runtime monitors ({@code LINT_N_PLUS_ONE} and
 * {@code GUARD_LONG_TRANSACTION}).
 *
 * @param enabled                   master switch for connection/transaction monitoring
 * @param nPlusOneThreshold         minimum number of identical {@code SELECT} executions within a
 *                                  single transaction or connection session before emitting
 *                                  {@code LINT_N_PLUS_ONE} (must be {@code >= 2})
 * @param maxTransactionDuration    maximum duration an explicit transaction may remain open
 *                                  before emitting {@code GUARD_LONG_TRANSACTION}
 * @param maxStatementsPerTransaction maximum statements executed in one explicit transaction
 *                                  before emitting {@code GUARD_LONG_TRANSACTION}
 * @since 0.3.0
 */
public record TransactionMonitorConfig(
        boolean enabled,
        int nPlusOneThreshold,
        Duration maxTransactionDuration,
        int maxStatementsPerTransaction) {

    public static final int DEFAULT_N_PLUS_ONE_THRESHOLD = 10;
    public static final Duration DEFAULT_MAX_TRANSACTION_DURATION = Duration.ofSeconds(5);
    public static final int DEFAULT_MAX_STATEMENTS_PER_TRANSACTION = 100;

    public TransactionMonitorConfig {
        if (nPlusOneThreshold < 2) {
            throw new IllegalArgumentException("nPlusOneThreshold must be >= 2");
        }
        Objects.requireNonNull(maxTransactionDuration, "maxTransactionDuration");
        if (maxTransactionDuration.isZero() || maxTransactionDuration.isNegative()) {
            throw new IllegalArgumentException("maxTransactionDuration must be > 0");
        }
        if (maxStatementsPerTransaction < 1) {
            throw new IllegalArgumentException("maxStatementsPerTransaction must be >= 1");
        }
    }

    /** Returns sensible production defaults (enabled, N+1 >= 10, tx > 5s or > 100 statements). */
    public static TransactionMonitorConfig defaults() {
        return new TransactionMonitorConfig(
                true,
                DEFAULT_N_PLUS_ONE_THRESHOLD,
                DEFAULT_MAX_TRANSACTION_DURATION,
                DEFAULT_MAX_STATEMENTS_PER_TRANSACTION);
    }

    /** Returns a disabled monitoring configuration. */
    public static TransactionMonitorConfig disabled() {
        return new TransactionMonitorConfig(
                false,
                DEFAULT_N_PLUS_ONE_THRESHOLD,
                DEFAULT_MAX_TRANSACTION_DURATION,
                DEFAULT_MAX_STATEMENTS_PER_TRANSACTION);
    }
}
