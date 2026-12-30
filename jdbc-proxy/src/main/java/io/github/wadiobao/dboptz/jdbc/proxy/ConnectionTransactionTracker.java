package io.github.wadiobao.dboptz.jdbc.proxy;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException;
import io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException.Reason;
import io.github.wadiobao.dboptz.kernel.api.OptzBypass;
import io.github.wadiobao.dboptz.sql.api.TransactionMonitorConfig;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.Fingerprints;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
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
 * contention, bounded to {@value #MAX_TRACKED_SELECTS} distinct fingerprints to prevent heap
 * growth on long-lived connections, and resetting cleanly on {@code commit()}, {@code rollback()},
 * {@code setAutoCommit(true)}, and {@code close()}.
 *
 * @since 0.3.0
 */
final class ConnectionTransactionTracker {

    static final String RULE_N_PLUS_ONE = "LINT_N_PLUS_ONE";
    static final String RULE_LONG_TRANSACTION = "GUARD_LONG_TRANSACTION";
    static final int MAX_TRACKED_SELECTS = 1_024;

    private final TransactionMonitorConfig config;
    private final RuleEngine engine;
    private final FindingPublisher publisher;
    private final Clock clock;

    private boolean autoCommit;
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
            Clock clock,
            boolean initialAutoCommit) {
        this.config = config == null ? TransactionMonitorConfig.disabled() : config;
        this.engine = Objects.requireNonNull(engine, "engine");
        this.publisher = publisher;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.autoCommit = initialAutoCommit;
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
        resetAll();
    }

    void onClose() {
        if (!config.enabled()) {
            return;
        }
        checkLongTransactionOnEnd();
        resetAll();
    }

    void onExecuteBatch() throws SQLException {
        if (!config.enabled() || !engine.runtimeControl().isEnabled()) {
            return;
        }
        OptzBypass.Scope bypass = OptzBypass.current();
        if (bypass != null && bypass.suppressAll()) {
            return;
        }
        if (!autoCommit || explicitSqlTransaction) {
            if (txStartMillis == 0L) {
                txStartMillis = clock.millis();
            }
            txStatementCount++;
            checkLongTransactionMidFlight("batch", bypass);
        }
    }

    void onBeforeExecute(String sql, String cachedFingerprint, boolean isBatchAdd) throws SQLException {
        if (!config.enabled() || isBatchAdd || sql == null || sql.isBlank()) {
            return;
        }
        if (!engine.runtimeControl().isEnabled()) {
            return;
        }
        OptzBypass.Scope bypass = OptzBypass.current();
        if (bypass != null && bypass.suppressAll()) {
            return;
        }

        String prefix = leadingKeywordPrefix(sql);
        if (isBeginCommand(prefix)) {
            explicitSqlTransaction = true;
            if (txStartMillis == 0L) {
                txStartMillis = clock.millis();
            }
            return;
        }
        if (isTransactionEndCommand(prefix)) {
            checkLongTransactionOnEnd();
            resetAll();
            return;
        }

        String fingerprint = cachedFingerprint != null ? cachedFingerprint : Fingerprints.hash(sql);

        if (!autoCommit || explicitSqlTransaction) {
            if (txStartMillis == 0L) {
                txStartMillis = clock.millis();
            }
            txStatementCount++;
            checkLongTransactionMidFlight(fingerprint, bypass);
        }

        if (isSelectQuery(prefix)) {
            checkNPlusOne(fingerprint, bypass);
        }
    }

    private void checkNPlusOne(String fingerprint, OptzBypass.Scope bypass) throws SQLException {
        Mode mode = engine.effectiveModeFor(RULE_N_PLUS_ONE, Mode.SUGGEST);
        if (mode == Mode.OFF) {
            return;
        }
        if (bypass != null && bypass.suppresses(RULE_N_PLUS_ONE)) {
            publishBypass(fingerprint, RULE_N_PLUS_ONE, bypass.reason());
            return;
        }
        Integer existing = selectCounts.get(fingerprint);
        if (existing == null && selectCounts.size() >= MAX_TRACKED_SELECTS) {
            return;
        }
        int count = existing == null ? 1 : existing + 1;
        selectCounts.put(fingerprint, count);

        if (count >= config.nPlusOneThreshold()) {
            boolean blocking = mode == Mode.ENFORCE && !engine.runtimeControl().isDryRun();
            String msg = "N+1 query pattern detected: identical SELECT executed " + count
                    + " times in a single transaction/connection session";
            // Deduplicate finding publication, but NEVER skip ENFORCE blocking on subsequent statements.
            if (nPlusOneReported.add(fingerprint)) {
                String suggestion = mode == Mode.OBSERVE ? null
                        : "Batch with JOIN FETCH, @EntityGraph, WHERE id = ANY(?), or DataLoader";
                publish(new Finding(RULE_N_PLUS_ONE, blocking ? Severity.ERROR : Severity.WARN,
                        mode, fingerprint, msg, suggestion, null, Instant.now(clock)));
            }
            if (blocking) {
                throw new SqlGuardViolationException(RULE_N_PLUS_ONE, Reason.RULE_VIOLATION, fingerprint,
                        "Statement blocked by rule " + RULE_N_PLUS_ONE + ": " + msg);
            }
        }
    }

    private void checkLongTransactionMidFlight(String fingerprint, OptzBypass.Scope bypass) throws SQLException {
        Mode mode = engine.effectiveModeFor(RULE_LONG_TRANSACTION, Mode.SUGGEST);
        if (mode == Mode.OFF) {
            return;
        }
        if (bypass != null && bypass.suppresses(RULE_LONG_TRANSACTION)) {
            publishBypass(fingerprint, RULE_LONG_TRANSACTION, bypass.reason());
            return;
        }
        boolean blocking = mode == Mode.ENFORCE && !engine.runtimeControl().isDryRun();
        long elapsedMs = Math.max(0L, clock.millis() - txStartMillis);
        long maxMs = config.maxTransactionDuration().toMillis();
        if (elapsedMs > maxMs) {
            String msg = "Transaction open for " + elapsedMs + " ms (threshold: " + maxMs
                    + " ms, statements: " + txStatementCount
                    + "); long or idle-in-transaction sessions hold locks and block PostgreSQL autovacuum";
            if (!txDurationReported) {
                txDurationReported = true;
                String suggestion = mode == Mode.OBSERVE ? null
                        : "Keep transactions short, avoid remote HTTP/IO calls inside @Transactional, or split batch work";
                publish(new Finding(RULE_LONG_TRANSACTION, blocking ? Severity.ERROR : Severity.WARN,
                        mode, fingerprint, msg, suggestion, null, Instant.now(clock)));
            }
            if (blocking) {
                throw new SqlGuardViolationException(RULE_LONG_TRANSACTION, Reason.RULE_VIOLATION, fingerprint,
                        "Statement blocked by rule " + RULE_LONG_TRANSACTION + ": " + msg);
            }
        }
        if (txStatementCount > config.maxStatementsPerTransaction()) {
            String msg = "Transaction executed " + txStatementCount + " statements (threshold: "
                    + config.maxStatementsPerTransaction() + ")";
            if (!txCountReported) {
                txCountReported = true;
                String suggestion = mode == Mode.OBSERVE ? null
                        : "Batch statements with JDBC addBatch/executeBatch or commit in smaller chunks";
                publish(new Finding(RULE_LONG_TRANSACTION, blocking ? Severity.ERROR : Severity.WARN,
                        mode, fingerprint, msg, suggestion, null, Instant.now(clock)));
            }
            if (blocking) {
                throw new SqlGuardViolationException(RULE_LONG_TRANSACTION, Reason.RULE_VIOLATION, fingerprint,
                        "Statement blocked by rule " + RULE_LONG_TRANSACTION + ": " + msg);
            }
        }
    }

    private void checkLongTransactionOnEnd() {
        if (txStartMillis == 0L || txDurationReported || !engine.runtimeControl().isEnabled()) {
            return;
        }
        Mode mode = engine.effectiveModeFor(RULE_LONG_TRANSACTION, Mode.SUGGEST);
        if (mode == Mode.OFF) {
            return;
        }
        OptzBypass.Scope bypass = OptzBypass.current();
        if (bypass != null && (bypass.suppressAll() || bypass.suppresses(RULE_LONG_TRANSACTION))) {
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

    private void publishBypass(String fingerprint, String ruleId, String reason) {
        String safe = reason.length() > 120 ? reason.substring(0, 120) + "..." : reason;
        publish(new Finding("ENGINE_BYPASS", Severity.WARN, Mode.OBSERVE, fingerprint,
                "bypassed (" + ruleId + "): " + safe, null, null, Instant.now(clock)));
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

    /**
     * Strips leading/interleaved SQL line comments, nested PostgreSQL block comments
     * ({@code /* /* ... *&#47; *&#47;}), and leading parentheses while collapsing whitespace into
     * single spaces, returning up to 48 uppercase characters of the command prefix so obfuscations
     * such as {@code START  TRANSACTION} or {@code ROLLBACK /* keep *&#47; TO SAVEPOINT sp1} are
     * recognised accurately.
     */
    static String leadingKeywordPrefix(String sql) {
        int i = 0;
        int len = sql.length();
        StringBuilder out = new StringBuilder(48);
        boolean pendingSpace = false;
        while (i < len && out.length() < 48) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                if (out.length() > 0) {
                    pendingSpace = true;
                }
                i++;
            } else if (c == '(' && out.length() == 0) {
                i++;
            } else if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                int nl = sql.indexOf('\n', i + 2);
                i = nl < 0 ? len : nl + 1;
                if (out.length() > 0) {
                    pendingSpace = true;
                }
            } else if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                int depth = 1;
                i += 2;
                while (i < len && depth > 0) {
                    char cur = sql.charAt(i);
                    char next = i + 1 < len ? sql.charAt(i + 1) : '\0';
                    if (cur == '/' && next == '*') {
                        depth++;
                        i += 2;
                    } else if (cur == '*' && next == '/') {
                        depth--;
                        i += 2;
                    } else {
                        i++;
                    }
                }
                if (out.length() > 0) {
                    pendingSpace = true;
                }
            } else {
                if (pendingSpace) {
                    out.append(' ');
                    pendingSpace = false;
                    if (out.length() >= 48) {
                        break;
                    }
                }
                out.append(Character.toUpperCase(c));
                i++;
            }
        }
        return out.toString();
    }

    private static boolean isBeginCommand(String upperPrefix) {
        return startsWithKeyword(upperPrefix, "BEGIN")
                || upperPrefix.startsWith("START TRANSACTION");
    }

    private static boolean isTransactionEndCommand(String upperPrefix) {
        if (startsWithKeyword(upperPrefix, "COMMIT")) {
            return !upperPrefix.startsWith("COMMIT PREPARED");
        }
        if (startsWithKeyword(upperPrefix, "ROLLBACK")) {
            // ROLLBACK TO [SAVEPOINT] keeps the outer transaction open; do NOT reset tracker!
            String rest = upperPrefix.substring("ROLLBACK".length()).trim();
            if (rest.startsWith("WORK")) {
                rest = rest.substring("WORK".length()).trim();
            } else if (rest.startsWith("TRANSACTION")) {
                rest = rest.substring("TRANSACTION".length()).trim();
            }
            return !rest.startsWith("TO ") && !rest.startsWith("TO\t") && !rest.startsWith("TO\n")
                    && !rest.startsWith("PREPARED");
        }
        return false;
    }

    private static boolean isSelectQuery(String upperPrefix) {
        return startsWithKeyword(upperPrefix, "SELECT") || startsWithKeyword(upperPrefix, "WITH");
    }

    private static boolean startsWithKeyword(String text, String keyword) {
        if (!text.startsWith(keyword)) {
            return false;
        }
        if (text.length() == keyword.length()) {
            return true;
        }
        char boundary = text.charAt(keyword.length());
        return Character.isWhitespace(boundary) || boundary == '(' || boundary == '/' || boundary == '-'
                || boundary == ';' || boundary == '*';
    }
}
