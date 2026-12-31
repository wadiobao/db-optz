package io.github.wadiobao.dboptz.jdbc.proxy;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzBypass;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.Fingerprints;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bounded per-{@link SmartDataSourceProxy} rolling-window detector for
 * {@value #RULE_IN_LIST_THRASHING}: catches ORM-generated queries that execute the same SQL
 * template with many distinct {@code IN (?, ?, ...)} list lengths within a 60-second window,
 * thrashing {@code pg_stat_statements}, JDBC prepared-statement caches, and Hibernate's
 * {@code QueryPlanCache} even when each individual {@code IN} list stays below {@code 100} items.
 *
 * <p>Zero-overhead fast path: queries without an {@code IN (...)} list ({@code maxInListSize == 0})
 * return immediately with zero allocations.
 *
 * @since 0.6.0
 */
final class InListArityTracker {

    static final String RULE_IN_LIST_THRASHING = "LINT_PLAN_CACHE_IN_LIST_THRASHING";
    static final int DEFAULT_DISTINCT_ARITY_THRESHOLD = 10;
    static final long DEFAULT_WINDOW_MILLIS = 60_000L;
    static final int MAX_TRACKED_TEMPLATES = 1_024;
    static final int MAX_CACHED_FINGERPRINTS = 4_096;

    private final RuleEngine engine;
    private final FindingPublisher publisher;
    private final Clock clock;
    private final int distinctArityThreshold;
    private final long windowMillis;
    private final ConcurrentHashMap<String, ArityWindow> windows = new ConcurrentHashMap<>();
    /**
     * Bounded hot-path cache mapping already-hashed raw SQL fingerprints to their IN-arity-normalized
     * template hash, avoiding repeated {@link #normalizeInLists(String)} scans and SHA-256 hashes on
     * steady-state {@code IN (?, ?, ...)} traffic.
     */
    private final ConcurrentHashMap<String, String> fingerprintToTemplate = new ConcurrentHashMap<>();

    InListArityTracker(RuleEngine engine, FindingPublisher publisher, Clock clock) {
        this(engine, publisher, clock, DEFAULT_DISTINCT_ARITY_THRESHOLD, DEFAULT_WINDOW_MILLIS);
    }

    InListArityTracker(
            RuleEngine engine,
            FindingPublisher publisher,
            Clock clock,
            int distinctArityThreshold,
            long windowMillis) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.publisher = publisher;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.distinctArityThreshold = Math.max(2, distinctArityThreshold);
        this.windowMillis = Math.max(1_000L, windowMillis);
    }

    void observe(String sql, SqlStatementInfo info, String statementFingerprint) {
        if (publisher == null || sql == null || info == null || !info.parsed()) {
            return;
        }
        int maxInArity = maxInListSizeOf(info);
        if (maxInArity <= 0) {
            return;
        }
        Mode mode = engine.effectiveModeFor(RULE_IN_LIST_THRASHING, Mode.SUGGEST);
        if (mode == Mode.OFF) {
            return;
        }
        OptzBypass.Scope bypass = OptzBypass.current();
        if (bypass != null && (bypass.suppressAll() || bypass.suppresses(RULE_IN_LIST_THRASHING))) {
            return;
        }

        String templateKey = statementFingerprint != null ? fingerprintToTemplate.get(statementFingerprint) : null;
        if (templateKey == null) {
            templateKey = Fingerprints.hash(normalizeInLists(sql));
            if (statementFingerprint != null) {
                if (fingerprintToTemplate.size() >= MAX_CACHED_FINGERPRINTS) {
                    fingerprintToTemplate.clear();
                }
                fingerprintToTemplate.putIfAbsent(statementFingerprint, templateKey);
            }
        }
        long now = clock.millis();

        if (!windows.containsKey(templateKey) && windows.size() >= MAX_TRACKED_TEMPLATES) {
            evictExpired(now);
            if (windows.size() >= MAX_TRACKED_TEMPLATES) {
                return;
            }
        }
        ArityWindow window = windows.computeIfAbsent(templateKey, k -> new ArityWindow(now));
        int distinctCount = window.record(maxInArity, now, windowMillis);
        if (distinctCount >= distinctArityThreshold && window.markReportedIfFirst()) {
            String fp = statementFingerprint != null ? statementFingerprint : templateKey;
            String msg = "Plan-cache IN-list thrashing detected: same SQL template executed with "
                    + distinctCount + " distinct IN(...) list sizes within " + (windowMillis / 1_000L)
                    + "s, fragmenting statement/plan caches";
            String suggestion = mode == Mode.OBSERVE ? null
                    : (engine.dialect().supportsArrayAnyBinding()
                            ? "Replace variable-length IN (?, ...) with '= ANY(?)' array binding, or enable "
                                    + "hibernate.query.in_clause_parameter_padding=true"
                            : "Enable hibernate.query.in_clause_parameter_padding=true to pad IN-list lengths "
                                    + "to powers of two");
            publisher.publish(List.of(new Finding(
                    RULE_IN_LIST_THRASHING,
                    Severity.WARN,
                    mode,
                    fp,
                    msg,
                    suggestion,
                    null,
                    Instant.now(clock))));
        }
    }

    private void evictExpired(long now) {
        windows.entrySet().removeIf(e -> e.getValue().isExpired(now, windowMillis));
    }

    private static int maxInListSizeOf(SqlStatementInfo info) {
        int max = 0;
        for (StatementInfo stmt : info.statements()) {
            if (stmt.maxInListSize() > max) {
                max = stmt.maxInListSize();
            }
        }
        return max;
    }

    /**
     * Collapses parenthesised {@code IN (...)} parameter/literal lists into {@code IN (?)} in a
     * single linear scan (immune to regex ReDoS) while respecting single-quoted string literals.
     */
    static String normalizeInLists(String sql) {
        int len = sql.length();
        StringBuilder out = new StringBuilder(len);
        int i = 0;
        boolean inSingleQuote = false;
        while (i < len) {
            char c = sql.charAt(i);
            if (inSingleQuote) {
                out.append(c);
                if (c == '\'') {
                    if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                        out.append('\'');
                        i += 2;
                        continue;
                    }
                    inSingleQuote = false;
                }
                i++;
                continue;
            }
            if (c == '\'') {
                inSingleQuote = true;
                out.append(c);
                i++;
                continue;
            }
            // Skip SQL line comments (-- ...\n) and nested block comments (/* ... */) verbatim.
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                int nl = sql.indexOf('\n', i + 2);
                int end = nl < 0 ? len : nl + 1;
                out.append(sql, i, end);
                i = end;
                continue;
            }
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                int start = i;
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
                out.append(sql, start, i);
                continue;
            }
            if ((c == 'i' || c == 'I')
                    && i + 1 < len
                    && (sql.charAt(i + 1) == 'n' || sql.charAt(i + 1) == 'N')
                    && (i == 0 || !isIdentChar(sql.charAt(i - 1)))
                    && (i + 2 >= len || !isIdentChar(sql.charAt(i + 2)))) {
                int j = i + 2;
                while (j < len && Character.isWhitespace(sql.charAt(j))) {
                    j++;
                }
                if (j < len && sql.charAt(j) == '(') {
                    int close = findFlatListClose(sql, j + 1);
                    if (close > j) {
                        out.append("IN (?)");
                        i = close + 1;
                        continue;
                    }
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /** Returns the closing {@code ')'} index if the paren encloses a flat value/param list (not a subquery). */
    private static int findFlatListClose(String sql, int start) {
        int len = sql.length();
        int i = start;
        while (i < len && Character.isWhitespace(sql.charAt(i))) {
            i++;
        }
        // Skip subqueries like IN (SELECT ...)
        if (i + 6 <= len && sql.regionMatches(true, i, "SELECT", 0, 6)
                && (i + 6 == len || !isIdentChar(sql.charAt(i + 6)))) {
            return -1;
        }
        boolean inQuote = false;
        while (i < len) {
            char c = sql.charAt(i);
            if (inQuote) {
                if (c == '\'') {
                    if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                        i += 2;
                        continue;
                    }
                    inQuote = false;
                }
            } else if (c == '\'') {
                inQuote = true;
            } else if (c == '(') {
                return -1; // Nested expression or subquery; do not collapse.
            } else if (c == ')') {
                return i;
            }
            i++;
        }
        return -1;
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static final class ArityWindow {
        private long windowStartMillis;
        private long lowBits;
        private long highBits;
        private boolean reported;

        ArityWindow(long nowMillis) {
            this.windowStartMillis = nowMillis;
        }

        synchronized int record(int arity, long nowMillis, long windowMillis) {
            if (nowMillis - windowStartMillis >= windowMillis) {
                windowStartMillis = nowMillis;
                lowBits = 0L;
                highBits = 0L;
                reported = false;
            }
            int bucket = Math.min(Math.max(arity, 1), 128) - 1;
            if (bucket < 64) {
                lowBits |= (1L << bucket);
            } else {
                highBits |= (1L << (bucket - 64));
            }
            return Long.bitCount(lowBits) + Long.bitCount(highBits);
        }

        synchronized boolean markReportedIfFirst() {
            if (reported) {
                return false;
            }
            reported = true;
            return true;
        }

        synchronized boolean isExpired(long nowMillis, long windowMillis) {
            return nowMillis - windowStartMillis >= windowMillis;
        }
    }
}
