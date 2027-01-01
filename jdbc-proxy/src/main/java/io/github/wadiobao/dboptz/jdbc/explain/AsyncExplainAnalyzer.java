package io.github.wadiobao.dboptz.jdbc.explain;

import io.github.wadiobao.dboptz.jdbc.metadata.JdbcMetadataExtractor;
import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics;
import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics.Result;
import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCache;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.Fingerprints;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementKind;
import io.github.wadiobao.dboptz.sql.api.explain.ExplainConfig;
import io.github.wadiobao.dboptz.sql.api.explain.PlanNode;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableStatsMetadata;
import io.github.wadiobao.dboptz.sql.api.parse.SqlStatementParser;
import java.sql.Connection;
import java.sql.SQLException;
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
 * Dialect-agnostic asynchronous {@code EXPLAIN} pipeline (never {@code ANALYZE}) on eligible
 * {@code SELECT} statements.
 *
 * <p>Delegates vendor-specific {@code EXPLAIN} execution and plan JSON/tree parsing to an
 * {@link ExplainDialect} SPI implementation (for example {@code db-optz-dialect-postgres}), while
 * centralising the 5-gate backpressure funnel (dedupe, sampling, lock-free CAS rate limit,
 * concurrency semaphore, bounded executor) and all 5 normalized {@link PlanNode} signal analyzers.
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
    /** Rule ID reported when a Sort or Hash node is estimated to spill beyond {@code work_mem}. */
    public static final String RULE_DISK_SPILL_RISK = "EXPLAIN_DISK_SPILL_RISK";
    /** Rule ID reported when an {@code Index Scan} can become an {@code Index Only Scan} via {@code INCLUDE}. */
    public static final String RULE_COVERING_INDEX_OPPORTUNITY = "OPT_COVERING_INDEX_OPPORTUNITY";

    private static final long DEFAULT_WORK_MEM_BYTES = 4L * 1024L * 1024L;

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
    private final ExplainDialect dialect;
    private final Clock clock;
    private final OptzCache<String, Boolean> dedupeCache;
    private final Semaphore concurrencyGuard;
    private final ExecutorService executor;
    /** Lock-free packed rate-limit state: high 32 bits = epoch minute, low 32 bits = count in minute. */
    private final AtomicLong rateLimitState = new AtomicLong(-1L);

    public AsyncExplainAnalyzer(
            DataSource dataSource,
            SqlStatementParser parser,
            FindingPublisher publisher,
            ExplainConfig config,
            ExplainMetrics metrics) {
        this(dataSource, parser, publisher, config, metrics, SchemaMetadata.EMPTY,
                Clock.systemUTC(), OptzCacheFactory.defaultFactory(), ExplainDialectLoader.defaultDialect());
    }

    /** Creates an analyzer with optional {@link SchemaMetadata} for stale-statistics detection. */
    public AsyncExplainAnalyzer(
            DataSource dataSource,
            SqlStatementParser parser,
            FindingPublisher publisher,
            ExplainConfig config,
            ExplainMetrics metrics,
            SchemaMetadata schemaMetadata) {
        this(dataSource, parser, publisher, config, metrics, schemaMetadata,
                Clock.systemUTC(), OptzCacheFactory.defaultFactory(), ExplainDialectLoader.defaultDialect());
    }

    /** Creates an analyzer with custom {@link SchemaMetadata} and {@link OptzCacheFactory}. */
    public AsyncExplainAnalyzer(
            DataSource dataSource,
            SqlStatementParser parser,
            FindingPublisher publisher,
            ExplainConfig config,
            ExplainMetrics metrics,
            SchemaMetadata schemaMetadata,
            OptzCacheFactory cacheFactory) {
        this(dataSource, parser, publisher, config, metrics, schemaMetadata,
                Clock.systemUTC(), cacheFactory, ExplainDialectLoader.defaultDialect());
    }

    /**
     * Creates an analyzer with an explicit {@link ExplainDialect}, {@link SchemaMetadata}, and
     * {@link OptzCacheFactory}.
     *
     * @since 0.5.0
     */
    public AsyncExplainAnalyzer(
            DataSource dataSource,
            SqlStatementParser parser,
            FindingPublisher publisher,
            ExplainConfig config,
            ExplainMetrics metrics,
            SchemaMetadata schemaMetadata,
            OptzCacheFactory cacheFactory,
            ExplainDialect dialect) {
        this(dataSource, parser, publisher, config, metrics, schemaMetadata,
                Clock.systemUTC(), cacheFactory, dialect);
    }

    AsyncExplainAnalyzer(
            DataSource dataSource,
            SqlStatementParser parser,
            FindingPublisher publisher,
            ExplainConfig config,
            ExplainMetrics metrics,
            Clock clock) {
        this(dataSource, parser, publisher, config, metrics, SchemaMetadata.EMPTY,
                clock, OptzCacheFactory.defaultFactory(), ExplainDialectLoader.defaultDialect());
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
                clock, OptzCacheFactory.defaultFactory(), ExplainDialectLoader.defaultDialect());
    }

    public AsyncExplainAnalyzer(
            DataSource dataSource,
            SqlStatementParser parser,
            FindingPublisher publisher,
            ExplainConfig config,
            ExplainMetrics metrics,
            SchemaMetadata schemaMetadata,
            Clock clock,
            OptzCacheFactory cacheFactory,
            ExplainDialect dialect) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.parser = Objects.requireNonNull(parser, "parser");
        this.publisher = publisher;
        this.config = Objects.requireNonNull(config, "config");
        this.metrics = metrics == null ? ExplainMetrics.NOOP : metrics;
        this.schemaMetadata = schemaMetadata == null ? SchemaMetadata.EMPTY : schemaMetadata;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.dialect = dialect == null ? ExplainDialectLoader.defaultDialect() : dialect;
        OptzCacheFactory factory = cacheFactory == null ? OptzCacheFactory.defaultFactory() : cacheFactory;
        this.dedupeCache = config.dedupeTtl().isZero()
                ? null
                : factory.createSizeBounded(10_000, config.dedupeTtl(), false);
        this.concurrencyGuard = new Semaphore(config.maxConcurrency());
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                config.maxConcurrency(),
                config.maxConcurrency(),
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(Math.max(1, config.maxConcurrency())),
                r -> {
                    Thread t = new Thread(r, "dboptz-explain");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        exec.allowCoreThreadTimeOut(true);
        this.executor = exec;
    }

    /** Returns the active {@link ExplainDialect}. */
    public ExplainDialect dialect() {
        return dialect;
    }

    /**
     * Submits a SQL statement for asynchronous {@code EXPLAIN} analysis if it is a plain read-only
     * {@code SELECT} and passes dedupe, sampling, rate-limit, and concurrency gates.
     *
     * <p>Never blocks and never throws.
     */
    public boolean submitIfEligible(String sql) {
        return submitIfEligible(sql, null, null);
    }

    /**
     * Submits a SQL statement reusing an already-parsed {@link SqlStatementInfo} and cached
     * fingerprint to avoid duplicate parsing and hashing on the JDBC hot path.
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
        // 5. Atomic dedupe reservation BEFORE consuming rate-limit quota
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
                    runExplain(sql, info, fingerprint);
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

    private void runExplain(String sql, SqlStatementInfo stmtInfo, String fingerprint) {
        int timeoutSeconds = Math.max(1, (int) Math.ceil(config.statementTimeout().toMillis() / 1000.0));
        try (Connection conn = dataSource.getConnection()) {
            try {
                conn.setReadOnly(true);
            } catch (SQLException ignored) {
                // Some pools/drivers disallow changing readOnly; planner-only EXPLAIN is still read-only.
            }

            ExplainDialect.ExplainOutcome outcome = dialect.explain(conn, sql, timeoutSeconds);
            switch (outcome.status()) {
                case SKIPPED_PARAMETERIZED -> {
                    metrics.record(Result.SKIPPED_PARAMETERIZED);
                    return;
                }
                case UNSUPPORTED -> {
                    metrics.record(Result.OK);
                    return;
                }
                case ERROR -> {
                    metrics.record(Result.ERROR);
                    return;
                }
                case OK -> {
                    if (outcome.plan().isEmpty()) {
                        metrics.record(Result.ERROR);
                        return;
                    }
                    List<Finding> findings = analyzePlan(outcome.plan().get(), stmtInfo, fingerprint);
                    if (findings.isEmpty()) {
                        metrics.record(Result.OK);
                        return;
                    }
                    if (publisher != null) {
                        publisher.publish(findings);
                    }
                }
            }
        } catch (SQLException e) {
            metrics.record(Result.ERROR);
            LOG.debug("async EXPLAIN failed for stmt={}: {} (sqlState={})",
                    fingerprint, e.getClass().getSimpleName(), e.getSQLState());
        } catch (RuntimeException e) {
            metrics.record(Result.ERROR);
            LOG.debug("async EXPLAIN failed for stmt={}: {}", fingerprint, e.getClass().getSimpleName());
        }
    }

    /**
     * Evaluates a parsed {@link PlanNode} tree for sequential scans, high-cost sorts, high-row
     * nested loops, inefficient post-index filters, stale statistics, disk-spill risk, and
     * covering-index opportunities.
     */
    public List<Finding> analyzePlan(PlanNode root, String fingerprint) {
        return analyzePlan(root, null, fingerprint, -1L);
    }

    /**
     * Evaluates a parsed {@link PlanNode} tree enriched with already-parsed {@link SqlStatementInfo}
     * (zero re-parsing) to synthesize concrete ESR/Covering index DDL recommendations.
     *
     * @since 0.6.0
     */
    public List<Finding> analyzePlan(PlanNode root, SqlStatementInfo stmtInfo, String fingerprint) {
        return analyzePlan(root, stmtInfo, fingerprint, -1L);
    }

    List<Finding> analyzePlan(
            PlanNode root, SqlStatementInfo stmtInfo, String fingerprint, long workMemBytesOverride) {
        List<Finding> findings = new ArrayList<>();
        Instant now = Instant.now(clock);
        String engine = dialect.dialectId();
        StatementInfo primaryStmt = (stmtInfo != null && stmtInfo.parsed() && !stmtInfo.statements().isEmpty())
                ? stmtInfo.statements().get(0) : null;

        // 1. Large Sequential Scans (+ ESR/Covering DDL recommendation)
        List<PlanNode> seqScans = root.findLargeSeqScans(config.minRowsThreshold());
        if (!seqScans.isEmpty()) {
            metrics.record(Result.SEQ_SCAN);
            for (PlanNode scan : seqScans) {
                String relation = scan.relationName() != null ? scan.relationName() : "unknown";
                TableMetadata tableMeta = lookupTable(relation);
                String suggestion = IndexDdlAdvisor.suggestEsrIndex(relation, primaryStmt, tableMeta, engine)
                        .map(ddl -> "Recommended index: " + ddl)
                        .orElse("Add an index supporting the WHERE/JOIN predicate or narrow the query");
                findings.add(new Finding(
                        RULE_ID,
                        Severity.WARN,
                        Mode.OBSERVE,
                        fingerprint,
                        "EXPLAIN detected Seq Scan on table '" + relation
                                + "' (estimated rows >= " + config.minRowsThreshold() + ")",
                        suggestion,
                        null,
                        now,
                        engine));
            }
        }

        // 2. High-Cost Sort (+ ESR/Covering DDL recommendation)
        List<PlanNode> highCostSorts = root.findHighCostSorts(
                config.highCostSortThreshold(), config.minRowsThreshold());
        if (!highCostSorts.isEmpty()) {
            metrics.record(Result.HIGH_COST_SORT);
            for (PlanNode sort : highCostSorts) {
                String keys = sanitizeSortKeys(sort.sortKey());
                String rel = firstRelationName(sort);
                TableMetadata tableMeta = rel != null ? lookupTable(rel) : null;
                String suggestion = (rel != null
                        ? IndexDdlAdvisor.suggestEsrIndex(rel, primaryStmt, tableMeta, engine)
                                .map(ddl -> "Recommended index: " + ddl)
                        : Optional.<String>empty())
                        .orElse("Add or align a B-tree index matching the Sort Key order (" + keys + ")");
                findings.add(new Finding(
                        RULE_HIGH_COST_SORT,
                        Severity.WARN,
                        Mode.OBSERVE,
                        fingerprint,
                        "EXPLAIN detected high-cost " + sort.nodeType() + " (cost="
                                + Math.round(sort.totalCost()) + ", rows=" + Math.round(sort.planRows())
                                + ", keys=" + keys + ")",
                        suggestion,
                        null,
                        now,
                        engine));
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
                        now,
                        engine));
            }
        }

        // 4. Inefficient Index Scan with Heavy Post-Index Filter (+ ESR/Covering DDL recommendation)
        List<PlanNode> inefficientIndexes = root.findInefficientIndexFilters(config.minRowsThreshold());
        if (!inefficientIndexes.isEmpty()) {
            metrics.record(Result.INEFFICIENT_INDEX_FILTER);
            for (PlanNode idxScan : inefficientIndexes) {
                String rel = idxScan.relationName() != null ? idxScan.relationName() : "unknown";
                String idx = idxScan.indexName() != null ? idxScan.indexName() : idxScan.nodeType();
                TableMetadata tableMeta = lookupTable(rel);
                String suggestion = IndexDdlAdvisor.suggestEsrIndex(rel, primaryStmt, tableMeta, engine)
                        .map(ddl -> "Recommended index: " + ddl)
                        .orElse("Include the filtered columns in a composite index or create a partial index on '" + rel + "'");
                findings.add(new Finding(
                        RULE_INEFFICIENT_INDEX_FILTER,
                        Severity.WARN,
                        Mode.OBSERVE,
                        fingerprint,
                        "EXPLAIN detected " + idxScan.nodeType() + " on '" + rel + "' using '" + idx
                                + "' with heavy post-index Filter",
                        suggestion,
                        null,
                        now,
                        engine));
            }
        }

        // 5. Stale Table Statistics (planner-only via table stats + plan row drift)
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
                            now,
                            engine));
                }
            }
        }

        // 6. Sort / Hash Disk-Spill Risk (Plan Rows * Plan Width > 80% of work_mem)
        long knownWorkMem = workMemBytesOverride > 0L
                ? workMemBytesOverride
                : (schemaMetadata instanceof JdbcMetadataExtractor jme ? jme.workMemBytes() : -1L);
        long effectiveWorkMem = knownWorkMem > 0L ? knownWorkMem : DEFAULT_WORK_MEM_BYTES;
        List<PlanNode> spillNodes = root.findDiskSpillCandidates(effectiveWorkMem, config.minRowsThreshold());
        if (!spillNodes.isEmpty()) {
            metrics.record(Result.DISK_SPILL_RISK);
            String workMemLabel = formatBytes(effectiveWorkMem) + (knownWorkMem > 0L ? "" : " default");
            for (PlanNode node : spillNodes) {
                long estBytes = (long) Math.min(Long.MAX_VALUE, node.planRows() * node.planWidth());
                String suggestion = "Hash".equals(node.nodeType())
                        ? "Reduce hash-join build side with selective filters or indexes, project fewer/narrower "
                                + "columns (avoid wide TOAST columns), or raise session work_mem for this query"
                        : "Eliminate the sort with a matching B-tree index, project fewer/narrower columns "
                                + "(avoid wide TOAST columns), or raise session work_mem for this query";
                findings.add(new Finding(
                        RULE_DISK_SPILL_RISK,
                        Severity.WARN,
                        Mode.OBSERVE,
                        fingerprint,
                        "EXPLAIN " + node.nodeType() + " estimated working set (~" + formatBytes(estBytes)
                                + ", rows=" + Math.round(node.planRows()) + ", width=" + node.planWidth()
                                + "B) exceeds 80% of work_mem (" + workMemLabel
                                + ") and risks spilling temp files to disk",
                        suggestion,
                        null,
                        now,
                        engine));
            }
        }

        // 7. Covering Index Opportunity (Index Scan -> Index Only Scan via INCLUDE)
        if (primaryStmt != null && schemaMetadata != SchemaMetadata.EMPTY) {
            Set<String> checkedIndexScans = new HashSet<>();
            boolean coveringRecorded = false;
            for (PlanNode idxScan : root.findIndexScansWithoutOnly()) {
                String rel = idxScan.relationName();
                String idx = idxScan.indexName();
                String dedupeKey = rel.toLowerCase(Locale.ROOT) + ":" + idx.toLowerCase(Locale.ROOT);
                if (!checkedIndexScans.add(dedupeKey)) {
                    continue;
                }
                TableMetadata tableMeta = lookupTable(rel);
                Optional<String> upgradeDdl = IndexDdlAdvisor.suggestCoveringUpgrade(
                        rel, idx, primaryStmt, tableMeta, engine);
                if (upgradeDdl.isPresent()) {
                    if (!coveringRecorded) {
                        metrics.record(Result.COVERING_INDEX_OPPORTUNITY);
                        coveringRecorded = true;
                    }
                    findings.add(new Finding(
                            RULE_COVERING_INDEX_OPPORTUNITY,
                            Severity.INFO,
                            Mode.OBSERVE,
                            fingerprint,
                            "EXPLAIN Index Scan on '" + rel + "' using '" + idx
                                    + "' fetches heap pages for only 1–2 small projected columns; "
                                    + "a covering index can unlock Index Only Scan",
                            "Upgrade to covering index: " + upgradeDdl.get(),
                            null,
                            now,
                            engine));
                }
            }
        }

        return findings;
    }

    private TableMetadata lookupTable(String relation) {
        if (schemaMetadata == SchemaMetadata.EMPTY || relation == null || relation.isBlank() || "unknown".equals(relation)) {
            return null;
        }
        return schemaMetadata.findTable(relation.toLowerCase(Locale.ROOT)).orElse(null);
    }

    private static String firstRelationName(PlanNode node) {
        if (node == null) {
            return null;
        }
        if (node.relationName() != null && !node.relationName().isBlank()) {
            return node.relationName();
        }
        for (PlanNode child : node.children()) {
            String found = firstRelationName(child);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static String formatBytes(long bytes) {
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        return Math.max(1L, bytes / 1024L) + " KB";
    }

    /**
     * Whitelists safe identifier/direction sort keys so deparsed SQL expressions containing user
     * literals or PII (for example {@code (ssn = '123-45-6789') DESC}) never leak into logs/SIEM.
     */
    public static String sanitizeSortKeys(List<String> sortKeys) {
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

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
