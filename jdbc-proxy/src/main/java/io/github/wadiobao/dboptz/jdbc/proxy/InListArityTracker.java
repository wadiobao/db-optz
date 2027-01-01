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
        int distinctCount = window.recordAndClaimReport(maxInArity, now, windowMillis, distinctArityThreshold);
        if (distinctCount >= distinctArityThreshold) {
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
     * single linear scan (immune to regex ReDoS) while respecting single-quoted string literals,
     * PostgreSQL {@code E'...'} backslash-escaped strings, dollar-quoted strings ({@code $$...$$} /
     * {@code $tag$...$tag$}), double-quoted identifiers, and SQL line/nested block comments.
     */
    static String normalizeInLists(String sql) {
        int len = sql.length();
        StringBuilder out = new StringBuilder(len);
        int i = 0;
        while (i < len) {
            char c = sql.charAt(i);
            // PostgreSQL E'...' / e'...' backslash-escaped string literal
            if ((c == 'E' || c == 'e')
                    && i + 1 < len && sql.charAt(i + 1) == '\''
                    && (i == 0 || !isIdentChar(sql.charAt(i - 1)))) {
                int end = skipEscapedSingleQuoted(sql, i + 1);
                out.append(sql, i, end);
                i = end;
                continue;
            }
            // Standard '...' SQL string literal
            if (c == '\'') {
                int end = skipStandardSingleQuoted(sql, i);
                out.append(sql, i, end);
                i = end;
                continue;
            }
            // Double-quoted identifier ("col'name")
            if (c == '"') {
                int end = skipDoubleQuoted(sql, i);
                out.append(sql, i, end);
                i = end;
                continue;
            }
            // PostgreSQL dollar-quoted string ($$...$$ or $tag$...$tag$)
            if (c == '$') {
                int tagEnd = matchDollarTagEnd(sql, i);
                if (tagEnd > i) {
                    String tag = sql.substring(i, tagEnd + 1);
                    int close = sql.indexOf(tag, tagEnd + 1);
                    int end = close < 0 ? len : close + tag.length();
                    out.append(sql, i, end);
                    i = end;
                    continue;
                }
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
                int end = skipBlockComment(sql, i);
                out.append(sql, i, end);
                i = end;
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
        while (i < len) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                int nl = sql.indexOf('\n', i + 2);
                i = nl < 0 ? len : nl + 1;
            } else if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i = skipBlockComment(sql, i);
            } else {
                break;
            }
        }
        // Skip subqueries like IN (SELECT ...) or IN (WITH ...)
        if ((i + 6 <= len && sql.regionMatches(true, i, "SELECT", 0, 6)
                && (i + 6 == len || !isIdentChar(sql.charAt(i + 6))))
                || (i + 4 <= len && sql.regionMatches(true, i, "WITH", 0, 4)
                        && (i + 4 == len || !isIdentChar(sql.charAt(i + 4))))) {
            return -1;
        }
        while (i < len) {
            char c = sql.charAt(i);
            if ((c == 'E' || c == 'e')
                    && i + 1 < len && sql.charAt(i + 1) == '\''
                    && (i == 0 || !isIdentChar(sql.charAt(i - 1)))) {
                i = skipEscapedSingleQuoted(sql, i + 1);
                continue;
            }
            if (c == '\'') {
                i = skipStandardSingleQuoted(sql, i);
                continue;
            }
            if (c == '"') {
                i = skipDoubleQuoted(sql, i);
                continue;
            }
            if (c == '$') {
                int tagEnd = matchDollarTagEnd(sql, i);
                if (tagEnd > i) {
                    String tag = sql.substring(i, tagEnd + 1);
                    int close = sql.indexOf(tag, tagEnd + 1);
                    i = close < 0 ? len : close + tag.length();
                    continue;
                }
            }
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                int nl = sql.indexOf('\n', i + 2);
                i = nl < 0 ? len : nl + 1;
                continue;
            }
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                i = skipBlockComment(sql, i);
                continue;
            }
            if (c == '(') {
                return -1; // Nested expression or subquery; do not collapse.
            }
            if (c == ')') {
                return i;
            }
            i++;
        }
        return -1;
    }

    private static int skipStandardSingleQuoted(String sql, int openQuoteIdx) {
        int len = sql.length();
        int i = openQuoteIdx + 1;
        while (i < len) {
            if (sql.charAt(i) == '\'') {
                if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return len;
    }

    private static int skipEscapedSingleQuoted(String sql, int openQuoteIdx) {
        int len = sql.length();
        int i = openQuoteIdx + 1;
        while (i < len) {
            char c = sql.charAt(i);
            if (c == '\\') {
                i += (i + 1 < len) ? 2 : 1;
                continue;
            }
            if (c == '\'') {
                if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return len;
    }

    private static int skipDoubleQuoted(String sql, int openQuoteIdx) {
        int len = sql.length();
        int i = openQuoteIdx + 1;
        while (i < len) {
            if (sql.charAt(i) == '"') {
                if (i + 1 < len && sql.charAt(i + 1) == '"') {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return len;
    }

    private static int skipBlockComment(String sql, int startIdx) {
        int len = sql.length();
        int depth = 1;
        int i = startIdx + 2;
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
        return i;
    }

    /** Matches {@code $$} or {@code $[A-Za-z_][A-Za-z_0-9]*$}; returns closing {@code '$'} index or {@code -1}. */
    private static int matchDollarTagEnd(String sql, int dollarIdx) {
        int len = sql.length();
        int j = dollarIdx + 1;
        if (j >= len) {
            return -1;
        }
        if (sql.charAt(j) == '$') {
            return j;
        }
        char first = sql.charAt(j);
        if (!(Character.isLetter(first) || first == '_')) {
            return -1;
        }
        j++;
        while (j < len && (j - dollarIdx) <= 64) {
            char ch = sql.charAt(j);
            if (ch == '$') {
                return j;
            }
            if (!(Character.isLetterOrDigit(ch) || ch == '_')) {
                return -1;
            }
            j++;
        }
        return -1;
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static final class ArityWindow {
        private static final int MAX_OVERFLOW_ARITIES = 32;

        private long windowStartMillis;
        private long lowBits;
        private long highBits;
        private int[] overflowArities;
        private int overflowCount;
        private boolean reported;

        ArityWindow(long nowMillis) {
            this.windowStartMillis = nowMillis;
        }

        /**
         * Atomically rolls over an expired window, records {@code arity}, and claims the single
         * report slot if {@code distinctCount >= threshold} (preventing window-rollover TOCTOU races).
         * Returns the distinct arity count when this call wins the report slot, or {@code 0} otherwise.
         */
        synchronized int recordAndClaimReport(int arity, long nowMillis, long windowMillis, int threshold) {
            if (nowMillis - windowStartMillis >= windowMillis) {
                windowStartMillis = nowMillis;
                lowBits = 0L;
                highBits = 0L;
                overflowCount = 0;
                reported = false;
            }
            int normalized = Math.max(arity, 1);
            if (normalized <= 128) {
                int bucket = normalized - 1;
                if (bucket < 64) {
                    lowBits |= (1L << bucket);
                } else {
                    highBits |= (1L << (bucket - 64));
                }
            } else {
                recordOverflowArity(normalized);
            }
            int distinct = Long.bitCount(lowBits) + Long.bitCount(highBits) + overflowCount;
            if (distinct >= threshold && !reported) {
                reported = true;
                return distinct;
            }
            return 0;
        }

        private void recordOverflowArity(int arity) {
            if (overflowArities == null) {
                overflowArities = new int[MAX_OVERFLOW_ARITIES];
            }
            for (int i = 0; i < overflowCount; i++) {
                if (overflowArities[i] == arity) {
                    return;
                }
            }
            if (overflowCount < overflowArities.length) {
                overflowArities[overflowCount++] = arity;
            }
        }

        synchronized boolean isExpired(long nowMillis, long windowMillis) {
            return nowMillis - windowStartMillis >= windowMillis;
        }
    }
}
