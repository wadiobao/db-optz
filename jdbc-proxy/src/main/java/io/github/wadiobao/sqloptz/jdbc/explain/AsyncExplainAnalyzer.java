package io.github.wadiobao.sqloptz.jdbc.explain;

import io.github.wadiobao.sqloptz.api.Finding;
import io.github.wadiobao.sqloptz.api.Mode;
import io.github.wadiobao.sqloptz.api.Severity;
import io.github.wadiobao.sqloptz.api.SqlStatementInfo;
import io.github.wadiobao.sqloptz.api.StatementInfo;
import io.github.wadiobao.sqloptz.api.StatementKind;
import io.github.wadiobao.sqloptz.api.cache.SqlOptzCache;
import io.github.wadiobao.sqloptz.api.cache.SqlOptzCacheFactory;
import io.github.wadiobao.sqloptz.api.explain.ExplainConfig;
import io.github.wadiobao.sqloptz.api.explain.ExplainMetrics;
import io.github.wadiobao.sqloptz.api.explain.ExplainMetrics.Result;
import io.github.wadiobao.sqloptz.api.explain.PlanNode;
import io.github.wadiobao.sqloptz.api.metadata.SchemaMetadata;
import io.github.wadiobao.sqloptz.api.metadata.TableMetadata;
import io.github.wadiobao.sqloptz.api.metadata.TableStatsMetadata;
import io.github.wadiobao.sqloptz.api.parse.SqlStatementParser;
import io.github.wadiobao.sqloptz.engine.FindingPublisher;
import io.github.wadiobao.sqloptz.engine.Fingerprints;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Asynchronously runs PostgreSQL {@code EXPLAIN (FORMAT JSON)} (never {@code ANALYZE}) on
 * eligible {@code SELECT} statements to detect full table scans ({@code Seq Scan}) on large tables
 * without blocking application traffic or overloading the database.
 *
 * <h2>Backpressure &amp; safety controls</h2>
 * <ul>
 *   <li><b>Never uses {@code ANALYZE}:</b> Planner-only estimation; never executes writes or takes locks.</li>
 *   <li><b>Deduplication:</b> Suppresses repeated explains of the same SQL fingerprint within {@link ExplainConfig#dedupeTtl()}.</li>
 *   <li><b>Sampling:</b> Samples eligible statements according to {@link ExplainConfig#sampleRate()}.</li>
 *   <li><b>Rate limiting:</b> Caps explains at {@link ExplainConfig#maxPerMinute()} per minute.</li>
 *   <li><b>Bounded concurrency:</b> Guards execution with a {@link Semaphore} using {@code tryAcquire()}.</li>
 *   <li><b>Parameterised queries:</b> On PostgreSQL 16+, uses {@code EXPLAIN (GENERIC_PLAN, FORMAT JSON)}
 *       after rewriting {@code ?} to {@code $1..$n}. On PostgreSQL 14–15, parameterised statements
 *       are skipped safely rather than substituting fabricated literals.</li>
 * </ul>
 *
 * @since 0.1.0
 */
public final class AsyncExplainAnalyzer implements AutoCloseable {

    /** Rule ID reported in findings when a large Sequential Scan is detected. */
    public static final String RULE_ID = "EXPLAIN_SEQ_SCAN";
    /** Rule ID reported when an expensive Sort node is detected. */
    public static final String RULE_HIGH_COST_SORT = "EXPLAIN_HIGH_COST_SORT";
    /** Rule ID reported when a high-row Nested Loop join is detected. */
    public static final String RULE_NESTED_LOOP_HIGH_ROWS = "EXPLAIN_NESTED_LOOP_HIGH_ROWS";
    /** Rule ID reported when an index scan performs heavy post-index filtering. */
    public static final String RULE_INEFFICIENT_INDEX_FILTER = "EXPLAIN_INEFFICIENT_INDEX_FILTER";
    /** Rule ID reported when planner table statistics appear stale. */
    public static final String RULE_STALE_STATS = "EXPLAIN_STALE_STATS";

    private static final Logger LOG = LoggerFactory.getLogger(AsyncExplainAnalyzer.class);

    /** Strict whitelist for safe Sort Key identifiers (prevents literal/PII leakage from expressions). */
    private static final Pattern SAFE_SORT_KEY = Pattern.compile(
            "^[a-zA-Z_][a-zA-Z0-9_.\"]*(\\s+(ASC|DESC))?(\\s+NULLS\\s+(FIRST|LAST))?$",
            Pattern.CASE_INSENSITIVE);
    private static final int MAX_SORT_KEYS = 4;
    private static final int MAX_SORT_KEY_LEN = 64;

    private final DataSource dataSource;
    private final SqlStatementParser parser;
    private final FindingPublisher publisher;
    private final ExplainConfig config;
    private final ExplainMetrics metrics;
    private final SchemaMetadata schemaMetadata;
    private final Clock clock;
    private final SqlOptzCache<String, Boolean> dedupeCache;
    private final Semaphore concurrencyGuard;
    private final ExecutorService executor;
    /** Lock-free packed rate-limit state: high 32 bits = epoch minute, low 32 bits = count in minute. */
    private final AtomicLong rateLimitState = new AtomicLong(-1L);
    private volatile int cachedPgMajorVersion = -1;

    public AsyncExplainAnalyzer(
            DataSource dataSource,
            SqlStatementParser parser,
            FindingPublisher publisher,
            ExplainConfig config,
            ExplainMetrics metrics) {
        this(dataSource, parser, publisher, config, metrics, SchemaMetadata.EMPTY,
                Clock.systemUTC(), SqlOptzCacheFactory.defaultFactory());
    }

    /**
     * Creates an analyzer with optional {@link SchemaMetadata} for stale-statistics detection.
     *
     * @since 0.3.0
     */
    public AsyncExplainAnalyzer(
            DataSource dataSource,
            SqlStatementParser parser,
            FindingPublisher publisher,
            ExplainConfig config,
            ExplainMetrics metrics,
            SchemaMetadata schemaMetadata) {
        this(dataSource, parser, publisher, config, metrics, schemaMetadata,
                Clock.systemUTC(), SqlOptzCacheFactory.defaultFactory());
    }

    /**
     * Creates an analyzer with custom {@link SchemaMetadata} and {@link SqlOptzCacheFactory}.
     *
     * @since 0.4.0
     */
    public AsyncExplainAnalyzer(
            DataSource dataSource,
            SqlStatementParser parser,
            FindingPublisher publisher,
            ExplainConfig config,
            ExplainMetrics metrics,
            SchemaMetadata schemaMetadata,
            SqlOptzCacheFactory cacheFactory) {
        this(dataSource, parser, publisher, config, metrics, schemaMetadata, Clock.systemUTC(), cacheFactory);
    }

    AsyncExplainAnalyzer(
            DataSource dataSource,
            SqlStatementParser parser,
            FindingPublisher publisher,
            ExplainConfig config,
            ExplainMetrics metrics,
            Clock clock) {
        this(dataSource, parser, publisher, config, metrics, SchemaMetadata.EMPTY,
                clock, SqlOptzCacheFactory.defaultFactory());
    }

    AsyncExplainAnalyzer(
            DataSource dataSource,
            SqlStatementParser parser,
            FindingPublisher publisher,
            ExplainConfig config,
            ExplainMetrics metrics,
            SchemaMetadata schemaMetadata,
            Clock clock) {
        this(dataSource, parser, publisher, config, metrics, schemaMetadata,
                clock, SqlOptzCacheFactory.defaultFactory());
    }

    AsyncExplainAnalyzer(
            DataSource dataSource,
            SqlStatementParser parser,
            FindingPublisher publisher,
            ExplainConfig config,
            ExplainMetrics metrics,
            SchemaMetadata schemaMetadata,
            Clock clock,
            SqlOptzCacheFactory cacheFactory) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.parser = Objects.requireNonNull(parser, "parser");
        this.publisher = publisher;
        this.config = Objects.requireNonNull(config, "config");
        this.metrics = metrics == null ? ExplainMetrics.NOOP : metrics;
        this.schemaMetadata = schemaMetadata == null ? SchemaMetadata.EMPTY : schemaMetadata;
        this.clock = Objects.requireNonNull(clock, "clock");
        SqlOptzCacheFactory factory = cacheFactory == null ? SqlOptzCacheFactory.defaultFactory() : cacheFactory;
        this.dedupeCache = config.dedupeTtl().isZero()
                ? null
                : factory.createSizeBounded(10_000, config.dedupeTtl(), false);
        this.concurrencyGuard = new Semaphore(config.maxConcurrency());
        // Bounded queue of size maxConcurrency absorbs the brief handoff window between
        // concurrencyGuard.release() and worker return to getTask(), eliminating spurious DROPPED_BUSY.
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                config.maxConcurrency(),
                config.maxConcurrency(),
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(Math.max(1, config.maxConcurrency())),
                r -> {
                    Thread t = new Thread(r, "sqloptz-explain");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        exec.allowCoreThreadTimeOut(true);
        this.executor = exec;
    }

    /**
     * Submits a SQL statement for asynchronous {@code EXPLAIN (FORMAT JSON)} analysis if it is a
     * plain read-only {@code SELECT} and passes dedupe, sampling, rate-limit, and concurrency gates.
     *
     * <p>Never blocks and never throws.
     *
     * @param sql the SQL text; may be {@code null}
     * @return {@code true} if submitted to the background worker, {@code false} if skipped/dropped
     */
    public boolean submitIfEligible(String sql) {
        return submitIfEligible(sql, null, null);
    }

    /**
     * Submits a SQL statement reusing an already-parsed {@link SqlStatementInfo} and cached
     * fingerprint to avoid duplicate parsing and hashing on the JDBC hot path.
     *
     * <p>Gates are ordered so sampled, busy, or rate-limited drops never poison the dedupe cache.
     *
     * @since 0.3.0
     */
    public boolean submitIfEligible(String sql, SqlStatementInfo cachedInfo, String cachedFingerprint) {
        if (!config.enabled() || sql == null || sql.isBlank()) {
            return false;
        }
        SqlStatementInfo info = cachedInfo != null ? cachedInfo : parser.parse(sql);
        if (!isEligibleRead(info)) {
            return false;
        }

        String fingerprint = cachedFingerprint != null
                ? cachedFingerprint
                : (info.fingerprint() != null ? info.fingerprint() : Fingerprints.hash(sql));

        // 1. Read-only dedupe check BEFORE mutating cache so drops never poison future queries
        if (dedupeCache != null && dedupeCache.getIfPresent(fingerprint) != null) {
            metrics.record(Result.DROPPED_DEDUPE);
            return false;
        }
        // 2. Sampling gate
        if (config.sampleRate() < 1.0 && ThreadLocalRandom.current().nextDouble() >= config.sampleRate()) {
            metrics.record(Result.DROPPED_SAMPLE);
            return false;
        }
        // 3. Read-only rate-limit check so quota-exhausted queries report DROPPED_RATE_LIMIT
        if (isRateLimited()) {
            metrics.record(Result.DROPPED_RATE_LIMIT);
            return false;
        }
        // 4. Concurrency gate before consuming rate-limit quota (busy drops never burn quota)
        if (!concurrencyGuard.tryAcquire()) {
            metrics.record(Result.DROPPED_BUSY);
            return false;
        }
        // 5. Atomic dedupe reservation BEFORE consuming rate-limit quota so thundering herds
        // losing putIfAbsent never burn the per-minute budget.
        if (dedupeCache != null && !dedupeCache.putIfAbsent(fingerprint, Boolean.TRUE)) {
            concurrencyGuard.release();
            metrics.record(Result.DROPPED_DEDUPE);
            return false;
        }
        // 6. Lock-free rate-limit consumption; roll back dedupe if quota was just exhausted.
        long minute = clock.millis() / 60_000L;
        if (!tryConsumeRateLimit(minute)) {
            if (dedupeCache != null) {
                dedupeCache.invalidate(fingerprint);
            }
            concurrencyGuard.release();
            metrics.record(Result.DROPPED_RATE_LIMIT);
            return false;
        }

        try {
            executor.execute(() -> {
                try {
                    runExplain(sql, fingerprint);
                } finally {
                    concurrencyGuard.release();
                }
            });
            metrics.record(Result.SUBMITTED);
            return true;
        } catch (RejectedExecutionException e) {
            releaseRateLimit(minute);
            concurrencyGuard.release();
            if (dedupeCache != null) {
                dedupeCache.invalidate(fingerprint);
            }
            metrics.record(Result.DROPPED_BUSY);
            return false;
        }
    }

    private static boolean isEligibleRead(SqlStatementInfo info) {
        if (!info.parsed() || info.statements().size() != 1) {
            return false;
        }
        StatementInfo stmt = info.statements().get(0);
        return stmt.kind() == StatementKind.SELECT
                && !stmt.effects().mayModifyData()
                && !stmt.effects().mayModifySchema()
                && !stmt.effects().opaque();
    }

    private boolean isRateLimited() {
        long minute = clock.millis() / 60_000L;
        long packed = rateLimitState.get();
        if (packed < 0L) {
            return false;
        }
        long stateMinute = packed >>> 32;
        int count = (int) packed;
        return stateMinute == minute && count >= config.maxPerMinute();
    }

    private boolean tryConsumeRateLimit(long minute) {
        while (true) {
            long packed = rateLimitState.get();
            long stateMinute = packed < 0L ? -1L : (packed >>> 32);
            int count = (stateMinute == minute) ? (int) packed : 0;
            if (count >= config.maxPerMinute()) {
                return false;
            }
            long next = (minute << 32) | ((count + 1L) & 0xFFFFFFFFL);
            if (rateLimitState.compareAndSet(packed, next)) {
                return true;
            }
        }
    }

    private void releaseRateLimit(long minute) {
        while (true) {
            long packed = rateLimitState.get();
            if (packed < 0L || (packed >>> 32) != minute) {
                return;
            }
            int count = (int) packed;
            if (count <= 0) {
                return;
            }
            long next = (minute << 32) | ((count - 1L) & 0xFFFFFFFFL);
            if (rateLimitState.compareAndSet(packed, next)) {
                return;
            }
        }
    }

    private void runExplain(String sql, String fingerprint) {
        PlaceholderRewrite rewritten = rewriteJdbcPlaceholders(sql);
        try (Connection conn = dataSource.getConnection()) {
            try {
                conn.setReadOnly(true);
            } catch (SQLException ignored) {
                // Some pools/drivers disallow changing readOnly; EXPLAIN without ANALYZE is still read-only.
            }

            String explainSql;
            if (rewritten.parameterCount > 0) {
                int majorVersion = cachedPgMajorVersion;
                if (majorVersion < 0) {
                    majorVersion = conn.getMetaData().getDatabaseMajorVersion();
                    cachedPgMajorVersion = majorVersion;
                }
                if (majorVersion < 16) {
                    metrics.record(Result.SKIPPED_PARAMETERIZED);
                    return;
                }
                explainSql = "EXPLAIN (GENERIC_PLAN, FORMAT JSON) " + rewritten.sql;
            } else {
                explainSql = "EXPLAIN (FORMAT JSON) " + sql;
            }

            String json = executeExplain(conn, explainSql);
            Optional<PlanNode> planOpt = ExplainPlanJsonParser.parse(json);
            if (planOpt.isEmpty()) {
                metrics.record(Result.ERROR);
                return;
            }

            List<Finding> findings = analyzePlan(planOpt.get(), fingerprint);
            if (findings.isEmpty()) {
                metrics.record(Result.OK);
                return;
            }
            if (publisher != null) {
                publisher.publish(findings);
            }
        } catch (SQLException e) {
            metrics.record(Result.ERROR);
            // Log only exception type & SQLState — PostgreSQL error messages may quote SQL literals.
            LOG.debug("async EXPLAIN failed for stmt={}: {} (sqlState={})",
                    fingerprint, e.getClass().getSimpleName(), e.getSQLState());
        } catch (RuntimeException e) {
            metrics.record(Result.ERROR);
            LOG.debug("async EXPLAIN failed for stmt={}: {}", fingerprint, e.getClass().getSimpleName());
        }
    }

    /**
     * Evaluates a parsed {@link PlanNode} tree for sequential scans, high-cost sorts, high-row
     * nested loops, inefficient post-index filters, and stale table statistics.
     */
    List<Finding> analyzePlan(PlanNode root, String fingerprint) {
        List<Finding> findings = new ArrayList<>();
        Instant now = Instant.now(clock);

        // 1. Large Sequential Scans
        List<PlanNode> seqScans = root.findLargeSeqScans(config.minRowsThreshold());
        if (!seqScans.isEmpty()) {
            metrics.record(Result.SEQ_SCAN);
            for (PlanNode scan : seqScans) {
                String relation = scan.relationName() != null ? scan.relationName() : "unknown";
                findings.add(new Finding(
                        RULE_ID,
                        Severity.WARN,
                        Mode.OBSERVE,
                        fingerprint,
                        "EXPLAIN detected Seq Scan on table '" + relation
                                + "' (estimated rows >= " + config.minRowsThreshold() + ")",
                        "Add an index supporting the WHERE/JOIN predicate or narrow the query",
                        null,
                        now));
            }
        }

        // 2. High-Cost Sort
        List<PlanNode> highCostSorts = root.findHighCostSorts(
                config.highCostSortThreshold(), config.minRowsThreshold());
        if (!highCostSorts.isEmpty()) {
            metrics.record(Result.HIGH_COST_SORT);
            for (PlanNode sort : highCostSorts) {
                String keys = sanitizeSortKeys(sort.sortKey());
                findings.add(new Finding(
                        RULE_HIGH_COST_SORT,
                        Severity.WARN,
                        Mode.OBSERVE,
                        fingerprint,
                        "EXPLAIN detected high-cost " + sort.nodeType() + " (cost="
                                + Math.round(sort.totalCost()) + ", rows=" + Math.round(sort.planRows())
                                + ", keys=" + keys + ")",
                        "Add or align a B-tree index matching the Sort Key order (" + keys + ")",
                        null,
                        now));
            }
        }

        // 3. Nested Loop on High Estimated Rows
        List<PlanNode> nestedLoops = root.findLargeNestedLoops(
                config.nestedLoopMinRows(), config.minRowsThreshold());
        if (!nestedLoops.isEmpty()) {
            metrics.record(Result.NESTED_LOOP_HIGH_ROWS);
            for (PlanNode nl : nestedLoops) {
                findings.add(new Finding(
                        RULE_NESTED_LOOP_HIGH_ROWS,
                        Severity.WARN,
                        Mode.OBSERVE,
                        fingerprint,
                        "EXPLAIN detected Nested Loop join with high estimated rows (rows="
                                + Math.round(nl.planRows()) + ", cost=" + Math.round(nl.totalCost()) + ")",
                        "Ensure join columns are indexed on the inner relation and run ANALYZE if row estimates are stale",
                        null,
                        now));
            }
        }

        // 4. Inefficient Index Scan with Heavy Post-Index Filter
        List<PlanNode> inefficientIndexes = root.findInefficientIndexFilters(config.minRowsThreshold());
        if (!inefficientIndexes.isEmpty()) {
            metrics.record(Result.INEFFICIENT_INDEX_FILTER);
            for (PlanNode idxScan : inefficientIndexes) {
                String rel = idxScan.relationName() != null ? idxScan.relationName() : "unknown";
                String idx = idxScan.indexName() != null ? idxScan.indexName() : idxScan.nodeType();
                findings.add(new Finding(
                        RULE_INEFFICIENT_INDEX_FILTER,
                        Severity.WARN,
                        Mode.OBSERVE,
                        fingerprint,
                        "EXPLAIN detected " + idxScan.nodeType() + " on '" + rel + "' using '" + idx
                                + "' with heavy post-index Filter",
                        "Include the filtered columns in a composite index or create a partial index on '" + rel + "'",
                        null,
                        now));
            }
        }

        // 5. Stale Table Statistics (planner-only via pg_stat_user_tables + plan row drift)
        if (schemaMetadata != SchemaMetadata.EMPTY) {
            Set<String> checkedTables = new HashSet<>();
            boolean staleRecorded = false;
            for (PlanNode scan : root.findRelationScans()) {
                String rel = scan.relationName().toLowerCase(Locale.ROOT);
                if (!checkedTables.add(rel)) {
                    continue;
                }
                Optional<TableMetadata> metaOpt = schemaMetadata.findTable(rel);
                if (metaOpt.isEmpty()) {
                    continue;
                }
                TableStatsMetadata stats = metaOpt.get().stats();
                boolean highMods = stats.modsSinceAnalyze() >= 10_000L
                        && stats.liveTuples() >= 0L
                        && stats.modsSinceAnalyze() >= Math.max(10_000L, (long) (stats.liveTuples() * 0.20));
                boolean zeroReltuplesWithLiveData = stats.estimatedRows() == 0L && stats.liveTuples() >= 1_000L;
                boolean unfilteredSeqDrift = "Seq Scan".equals(scan.nodeType())
                        && (scan.filter() == null || scan.filter().isBlank())
                        && stats.liveTuples() >= 1_000L
                        && scan.planRows() > 0.0
                        && (stats.liveTuples() / scan.planRows() >= config.staleStatsDriftFactor()
                                || scan.planRows() / stats.liveTuples() >= config.staleStatsDriftFactor());
                if (highMods || zeroReltuplesWithLiveData || unfilteredSeqDrift) {
                    if (!staleRecorded) {
                        metrics.record(Result.STALE_STATS);
                        staleRecorded = true;
                    }
                    findings.add(new Finding(
                            RULE_STALE_STATS,
                            Severity.WARN,
                            Mode.OBSERVE,
                            fingerprint,
                            "Table '" + rel + "' appears to have stale planner statistics "
                                    + "(reltuples=" + stats.estimatedRows()
                                    + ", liveTuples=" + stats.liveTuples()
                                    + ", modsSinceAnalyze=" + stats.modsSinceAnalyze() + ")",
                            "Run ANALYZE " + rel + " or tune autovacuum_analyze_scale_factor",
                            null,
                            now));
                }
            }
        }

        return findings;
    }

    /**
     * Whitelists safe identifier/direction sort keys so deparsed SQL expressions containing user
     * literals or PII (for example {@code (ssn = '123-45-6789') DESC}) never leak into logs/SIEM.
     */
    static String sanitizeSortKeys(List<String> sortKeys) {
        if (sortKeys == null || sortKeys.isEmpty()) {
            return "ORDER BY/GROUP BY";
        }
        int limit = Math.min(sortKeys.size(), MAX_SORT_KEYS);
        List<String> safe = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            String raw = sortKeys.get(i);
            if (raw != null) {
                String trimmed = raw.trim();
                if (trimmed.length() <= MAX_SORT_KEY_LEN && SAFE_SORT_KEY.matcher(trimmed).matches()) {
                    safe.add(trimmed);
                } else {
                    safe.add("<expr>");
                }
            }
        }
        if (sortKeys.size() > MAX_SORT_KEYS) {
            safe.add("...");
        }
        return safe.isEmpty() ? "ORDER BY/GROUP BY" : String.join(", ", safe);
    }

    private String executeExplain(Connection conn, String explainSql) throws SQLException {
        int timeoutSeconds = Math.max(1, (int) Math.ceil(config.statementTimeout().toMillis() / 1000.0));
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(timeoutSeconds);
            try (ResultSet rs = stmt.executeQuery(explainSql)) {
                StringBuilder sb = new StringBuilder();
                while (rs.next()) {
                    sb.append(rs.getString(1));
                }
                return sb.toString();
            }
        }
    }

    record PlaceholderRewrite(String sql, int parameterCount) {
    }

    /**
     * Rewrites unquoted JDBC {@code ?} placeholders outside string literals (including PostgreSQL
     * {@code E'...'} escape strings and {@code $tag$...$tag$} dollar-quoted strings), quoted
     * identifiers, comments, and {@code ??} JSONB escapes into PostgreSQL positional parameters
     * ({@code $1}, {@code $2}, ...) for {@code GENERIC_PLAN}.
     */
    static PlaceholderRewrite rewriteJdbcPlaceholders(String sql) {
        StringBuilder out = new StringBuilder(sql.length() + 16);
        int count = 0;
        boolean inSingleQuote = false;
        boolean escapeString = false;
        boolean inDoubleQuote = false;
        boolean inLineComment = false;
        int blockCommentDepth = 0;
        String dollarTag = null;

        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            char next = i + 1 < sql.length() ? sql.charAt(i + 1) : '\0';

            if (inLineComment) {
                out.append(c);
                if (c == '\n') {
                    inLineComment = false;
                }
                continue;
            }
            if (blockCommentDepth > 0) {
                out.append(c);
                if (c == '/' && next == '*') {
                    out.append(next);
                    i++;
                    blockCommentDepth++;
                } else if (c == '*' && next == '/') {
                    out.append(next);
                    i++;
                    blockCommentDepth--;
                }
                continue;
            }
            if (dollarTag != null) {
                if (c == '$' && sql.startsWith(dollarTag, i)) {
                    out.append(dollarTag);
                    i += dollarTag.length() - 1;
                    dollarTag = null;
                } else {
                    out.append(c);
                }
                continue;
            }
            if (inSingleQuote) {
                out.append(c);
                if (escapeString && c == '\\' && i + 1 < sql.length()) {
                    out.append(next);
                    i++;
                } else if (c == '\'' && next == '\'') {
                    out.append(next);
                    i++;
                } else if (c == '\'') {
                    inSingleQuote = false;
                    escapeString = false;
                }
                continue;
            }
            if (inDoubleQuote) {
                out.append(c);
                if (c == '"' && next == '"') {
                    out.append(next);
                    i++;
                } else if (c == '"') {
                    inDoubleQuote = false;
                }
                continue;
            }

            if (c == '-' && next == '-') {
                inLineComment = true;
                out.append(c).append(next);
                i++;
            } else if (c == '/' && next == '*') {
                blockCommentDepth = 1;
                out.append(c).append(next);
                i++;
            } else if ((c == 'E' || c == 'e') && next == '\''
                    && (i == 0 || !isIdentifierPart(sql.charAt(i - 1)))) {
                inSingleQuote = true;
                escapeString = true;
                out.append(c).append(next);
                i++;
            } else if (c == '\'') {
                inSingleQuote = true;
                escapeString = false;
                out.append(c);
            } else if (c == '"') {
                inDoubleQuote = true;
                out.append(c);
            } else if (c == '$') {
                String tag = matchDollarTag(sql, i);
                if (tag != null) {
                    dollarTag = tag;
                    out.append(tag);
                    i += tag.length() - 1;
                } else {
                    out.append(c);
                }
            } else if (c == '?') {
                if (next == '?') {
                    // pgjdbc escaped literal '?' (used by PostgreSQL JSONB operators)
                    out.append("??");
                    i++;
                } else {
                    count++;
                    out.append('$').append(count);
                }
            } else {
                out.append(c);
            }
        }
        return new PlaceholderRewrite(out.toString(), count);
    }

    private static boolean isIdentifierPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static String matchDollarTag(String sql, int start) {
        int j = start + 1;
        if (j < sql.length() && sql.charAt(j) == '$') {
            return "$$";
        }
        if (j < sql.length() && (Character.isLetter(sql.charAt(j)) || sql.charAt(j) == '_')) {
            j++;
            while (j < sql.length() && isIdentifierPart(sql.charAt(j))) {
                j++;
            }
            if (j < sql.length() && sql.charAt(j) == '$') {
                return sql.substring(start, j + 1);
            }
        }
        return null;
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
