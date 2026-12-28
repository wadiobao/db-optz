package io.github.wadiobao.sqloptz.jdbc.proxy;

import io.github.wadiobao.sqloptz.api.Finding;
import io.github.wadiobao.sqloptz.api.Mode;
import io.github.wadiobao.sqloptz.api.Severity;
import io.github.wadiobao.sqloptz.api.SqlGuardViolationException;
import io.github.wadiobao.sqloptz.api.SqlGuardViolationException.Reason;
import io.github.wadiobao.sqloptz.api.SqlOptzBypass;
import io.github.wadiobao.sqloptz.api.TransactionMonitorConfig;
import io.github.wadiobao.sqloptz.engine.FindingPublisher;
import io.github.wadiobao.sqloptz.engine.Fingerprints;
import io.github.wadiobao.sqloptz.engine.RuleEngine;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Per-{@link java.sql.Connection} lifecycle monitor detecting:
 * <ul>
 *   <li><b>{@value #RULE_N_PLUS_ONE}:</b> Repeated identical {@code SELECT} executions within a
 *       single transaction or borrowed connection session (excluding {@code addBatch()}).</li>
 *   <li><b>{@value #RULE_LONG_TRANSACTION}:</b> Explicit transactions ({@code autoCommit=false} or
 *       {@code BEGIN}) exceeding duration (including {@code idle in transaction} gaps) or statement
 *       count limits.</li>
 * </ul>
 *
 * <p>Owned exclusively by a single proxied {@code Connection} instance, avoiding global lock
 * contention and resetting cleanly on {@code commit()}, {@code rollback()},
 * {@code setAutoCommit(true)}, and {@code close()} so connection pools (HikariCP) never bleed
 * state between requests.
 *
 * @since 0.3.0
 */
final class ConnectionTransactionTracker {

    static final String RULE_N_PLUS_ONE = "LINT_N_PLUS_ONE";
    static final String RULE_LONG_TRANSACTION = "GUARD_LONG_TRANSACTION";

    private final TransactionMonitorConfig config;
    private final RuleEngine engine;
    private final FindingPublisher publisher;
    private final Clock clock;

    private boolean autoCommit = true;
    private boolean explicitSqlTransaction;
    private long txStartMillis;
    private int txStatementCount;
    private boolean txDurationReported;
    private boolean txCountReported;

    private final Map<String, Integer> selectCounts = new HashMap<>();
    private final Set<String> nPlusOneReported = new HashSet<>();

    ConnectionTransactionTracker(
            TransactionMonitorConfig config,
            RuleEngine engine,
            FindingPublisher publisher,
            Clock clock) {
        this.config = config == null ? TransactionMonitorConfig.disabled() : config;
        this.engine = Objects.requireNonNull(engine, "engine");
        this.publisher = publisher;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    void onSetAutoCommit(boolean newAutoCommit) {
        if (!config.enabled()) {
            this.autoCommit = newAutoCommit;
            return;
        }
        if (newAutoCommit && !this.autoCommit) {
            checkLongTransactionOnEnd();
            resetAll();
        } else if (!newAutoCommit && this.autoCommit) {
            resetAll();
        }
        this.autoCommit = newAutoCommit;
    }

    void onCommitOrRollback() {
        if (!config.enabled()) {
            return;
        }
        checkLongTransactionOnEnd();
        // Reset active transaction timer; next statement lazily starts the next transaction
        // matching PostgreSQL's implicit BEGIN semantics.
        resetAll();
    }

    void onClose() {
        if (!config.enabled()) {
            return;
        }
        checkLongTransactionOnEnd();
        resetAll();
    }

    void onBeforeExecute(String sql, boolean isBatchAdd) throws SQLException {
        if (!config.enabled() || isBatchAdd || sql == null || sql.isBlank()) {
            return;
        }
        if (!engine.runtimeControl().isEnabled()) {
            return;
        }
        SqlOptzBypass.Scope bypass = SqlOptzBypass.current();
        if (bypass != null && bypass.suppressAll()) {
            return;
        }

        String trimmedUpper = leadingKeywordPrefix(sql);
        if (trimmedUpper.startsWith("BEGIN") || trimmedUpper.startsWith("START TRANSACTION")) {
            explicitSqlTransaction = true;
            if (txStartMillis == 0L) {
                txStartMillis = clock.millis();
            }
            return;
        }
        if (trimmedUpper.startsWith("COMMIT") || trimmedUpper.startsWith("ROLLBACK")) {
            checkLongTransactionOnEnd();
            resetAll();
            return;
        }

        String fingerprint = Fingerprints.hash(sql);

        if (!autoCommit || explicitSqlTransaction) {
            if (txStartMillis == 0L) {
                txStartMillis = clock.millis();
            }
            txStatementCount++;
            checkLongTransactionMidFlight(fingerprint, bypass);
        }

        if (isSelectQuery(trimmedUpper)) {
            checkNPlusOne(fingerprint, bypass);
        }
    }

    private void checkNPlusOne(String fingerprint, SqlOptzBypass.Scope bypass) throws SQLException {
        if (bypass != null && bypass.suppresses(RULE_N_PLUS_ONE)) {
            return;
        }
        Mode mode = engine.effectiveModeFor(RULE_N_PLUS_ONE, Mode.SUGGEST);
        if (mode == Mode.OFF) {
            return;
        }
        int count = selectCounts.merge(fingerprint, 1, Integer::sum);
        if (count >= config.nPlusOneThreshold() && nPlusOneReported.add(fingerprint)) {
            String msg = "N+1 query pattern detected: identical SELECT executed " + count
                    + " times in a single transaction/connection session";
            String suggestion = mode == Mode.OBSERVE ? null
                    : "Batch with JOIN FETCH, @EntityGraph, WHERE id = ANY(?), or DataLoader";
            publish(new Finding(RULE_N_PLUS_ONE, Severity.WARN, mode, fingerprint, msg, suggestion, null,
                    Instant.now(clock)));
            if (mode == Mode.ENFORCE && !engine.runtimeControl().isDryRun()) {
                throw new SqlGuardViolationException(RULE_N_PLUS_ONE, Reason.RULE_VIOLATION, fingerprint,
                        "Statement blocked by rule " + RULE_N_PLUS_ONE + ": " + msg);
            }
        }
    }

    private void checkLongTransactionMidFlight(String fingerprint, SqlOptzBypass.Scope bypass) throws SQLException {
        if (bypass != null && bypass.suppresses(RULE_LONG_TRANSACTION)) {
            return;
        }
        Mode mode = engine.effectiveModeFor(RULE_LONG_TRANSACTION, Mode.SUGGEST);
        if (mode == Mode.OFF) {
            return;
        }
        long elapsedMs = Math.max(0L, clock.millis() - txStartMillis);
        long maxMs = config.maxTransactionDuration().toMillis();
        if (elapsedMs > maxMs && !txDurationReported) {
            txDurationReported = true;
            String msg = "Transaction open for " + elapsedMs + " ms (threshold: " + maxMs
                    + " ms, statements: " + txStatementCount
                    + "); long or idle-in-transaction sessions hold locks and block PostgreSQL autovacuum";
            String suggestion = mode == Mode.OBSERVE ? null
                    : "Keep transactions short, avoid remote HTTP/IO calls inside @Transactional, or split batch work";
            publish(new Finding(RULE_LONG_TRANSACTION, Severity.WARN, mode, fingerprint, msg, suggestion, null,
                    Instant.now(clock)));
            if (mode == Mode.ENFORCE && !engine.runtimeControl().isDryRun()) {
                throw new SqlGuardViolationException(RULE_LONG_TRANSACTION, Reason.RULE_VIOLATION, fingerprint,
                        "Statement blocked by rule " + RULE_LONG_TRANSACTION + ": " + msg);
            }
        }
        if (txStatementCount > config.maxStatementsPerTransaction() && !txCountReported) {
            txCountReported = true;
            String msg = "Transaction executed " + txStatementCount + " statements (threshold: "
                    + config.maxStatementsPerTransaction() + ")";
            String suggestion = mode == Mode.OBSERVE ? null
                    : "Batch statements with JDBC addBatch/executeBatch or commit in smaller chunks";
            publish(new Finding(RULE_LONG_TRANSACTION, Severity.WARN, mode, fingerprint, msg, suggestion, null,
                    Instant.now(clock)));
            if (mode == Mode.ENFORCE && !engine.runtimeControl().isDryRun()) {
                throw new SqlGuardViolationException(RULE_LONG_TRANSACTION, Reason.RULE_VIOLATION, fingerprint,
                        "Statement blocked by rule " + RULE_LONG_TRANSACTION + ": " + msg);
            }
        }
    }

    private void checkLongTransactionOnEnd() {
        if (txStartMillis == 0L || txDurationReported || !engine.runtimeControl().isEnabled()) {
            return;
        }
        SqlOptzBypass.Scope bypass = SqlOptzBypass.current();
        if (bypass != null && (bypass.suppressAll() || bypass.suppresses(RULE_LONG_TRANSACTION))) {
            return;
        }
        Mode mode = engine.effectiveModeFor(RULE_LONG_TRANSACTION, Mode.SUGGEST);
        if (mode == Mode.OFF) {
            return;
        }
        long elapsedMs = Math.max(0L, clock.millis() - txStartMillis);
        long maxMs = config.maxTransactionDuration().toMillis();
        if (elapsedMs > maxMs) {
            txDurationReported = true;
            String msg = "Transaction held open for " + elapsedMs + " ms before completion (threshold: "
                    + maxMs + " ms, statements: " + txStatementCount
                    + "); check for idle-in-transaction work";
            String suggestion = mode == Mode.OBSERVE ? null
                    : "Move non-database I/O outside @Transactional boundaries";
            publish(new Finding(RULE_LONG_TRANSACTION, Severity.WARN, mode, "tx", msg, suggestion, null,
                    Instant.now(clock)));
        }
    }

    private void publish(Finding finding) {
        if (publisher != null) {
            publisher.publish(List.of(finding));
        }
    }

    private void resetAll() {
        explicitSqlTransaction = false;
        txStartMillis = 0L;
        txStatementCount = 0;
        txDurationReported = false;
        txCountReported = false;
        selectCounts.clear();
        nPlusOneReported.clear();
    }

    private static String leadingKeywordPrefix(String sql) {
        int i = 0;
        int len = sql.length();
        while (i < len) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                int nl = sql.indexOf('\n', i + 2);
                i = nl < 0 ? len : nl + 1;
            } else if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                i = end < 0 ? len : end + 2;
            } else {
                break;
            }
        }
        int end = Math.min(len, i + 24);
        return sql.substring(i, end).toUpperCase(Locale.ROOT);
    }

    private static boolean isSelectQuery(String upperPrefix) {
        return upperPrefix.startsWith("SELECT ")
                || upperPrefix.startsWith("SELECT\t")
                || upperPrefix.startsWith("SELECT\n")
                || upperPrefix.startsWith("WITH ");
    }
}
