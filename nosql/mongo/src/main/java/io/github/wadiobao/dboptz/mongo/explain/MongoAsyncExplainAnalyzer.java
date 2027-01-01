package io.github.wadiobao.dboptz.mongo.explain;

import com.mongodb.client.MongoDatabase;
import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics;
import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics.Result;
import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCache;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.mongo.api.MongoExplainConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoGuardViolationException;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoSortField;
import io.github.wadiobao.dboptz.mongo.explain.MongoExplainPlanInspector.ExplainSignals;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.bson.BsonDocument;
import org.bson.BsonInt64;
import org.bson.BsonString;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Asynchronous {@code QUERY_PLANNER}-only MongoDB explain pipeline backed by a 5-gate backpressure
 * funnel (shape dedupe cache, probabilistic sampling, concurrency semaphore, lock-free CAS
 * per-minute rate limit, and bounded daemon executor).
 *
 * <p>Allocates zero caches, semaphores, or threads when {@code config.enabled()} is {@code false},
 * evaluates {@code innerCmdSupplier} strictly after all backpressure gates pass, sets
 * {@code corePoolSize = maxConcurrent} with {@code allowCoreThreadTimeOut(true)} so configured
 * parallelism actually takes effect, and never poisons the dedupe cache on queue rejection.
 *
 * @since 0.5.0
 */
public final class MongoAsyncExplainAnalyzer implements AutoCloseable {

    /** Rule ID emitted when {@code QUERY_PLANNER} chooses a full collection scan ({@code COLLSCAN}). */
    public static final String RULE_COLLSCAN = "MONGO_LINT_COLLSCAN";
    /** Rule ID emitted when {@code QUERY_PLANNER} requires a blocking in-memory {@code SORT}. */
    public static final String RULE_IN_MEMORY_SORT = "MONGO_LINT_IN_MEMORY_SORT";
    /** Rule ID emitted when an {@code IXSCAN} key order violates the ESR rule and forces an in-memory {@code SORT}. */
    public static final String RULE_ESR_VIOLATION = "MONGO_OPT_ESR_VIOLATION";
    /** Rule ID emitted when a {@code FETCH} over {@code IXSCAN} misses {@code PROJECTION_COVERED} solely due to implicit {@code _id}. */
    public static final String RULE_UNCOVERED_MISSING_ID_EXCLUSION = "MONGO_OPT_UNCOVERED_MISSING_ID_EXCLUSION";

    private static final int MAX_ESR_KEYS = 5;

    private static final Logger LOG = LoggerFactory.getLogger(MongoAsyncExplainAnalyzer.class);

    private final FindingPublisher publisher;
    private final MongoExplainConfig config;
    private final ExplainMetrics metrics;
    private final Clock clock;
    private final OptzCache<String, Boolean> dedupeCache;
    private final Semaphore concurrencyGuard;
    private final ExecutorService executor;
    /** Packed lock-free rate-limit state: high 32 bits = epoch minute, low 32 bits = count in minute. */
    private final AtomicLong rateLimitState = new AtomicLong(-1L);

    public MongoAsyncExplainAnalyzer(
            FindingPublisher publisher,
            MongoExplainConfig config,
            ExplainMetrics metrics,
            OptzCacheFactory cacheFactory) {
        this(publisher, config, metrics, Clock.systemUTC(), cacheFactory);
    }

    public MongoAsyncExplainAnalyzer(
            FindingPublisher publisher,
            MongoExplainConfig config,
            ExplainMetrics metrics,
            Clock clock,
            OptzCacheFactory cacheFactory) {
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.config = config == null ? MongoExplainConfig.DISABLED : config;
        this.metrics = metrics == null ? ExplainMetrics.NOOP : metrics;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        if (this.config.enabled()) {
            OptzCacheFactory cf = cacheFactory == null ? OptzCacheFactory.defaultFactory() : cacheFactory;
            this.dedupeCache = cf.createSizeBounded(this.config.dedupeMaxEntries(), this.config.dedupeTtl(), false);
            this.concurrencyGuard = new Semaphore(this.config.maxConcurrent());
            ThreadPoolExecutor tpe = new ThreadPoolExecutor(
                    this.config.maxConcurrent(),
                    this.config.maxConcurrent(),
                    30L,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(this.config.queueCapacity()),
                    r -> {
                        Thread t = new Thread(r, "db-optz-mongo-explain");
                        t.setDaemon(true);
                        return t;
                    },
                    new ThreadPoolExecutor.AbortPolicy());
            tpe.allowCoreThreadTimeOut(true);
            this.executor = tpe;
        } else {
            this.dedupeCache = null;
            this.concurrencyGuard = null;
            this.executor = null;
        }
    }

    /** Returns {@code true} when background {@code QUERY_PLANNER} explain analysis is enabled. */
    public boolean isEnabled() {
        return config.enabled() && executor != null;
    }

    /** Submits a pre-built {@code find} or read-only {@code aggregate} command for async explain. */
    public boolean submitIfEligible(
            MongoDatabase rawDatabase,
            String collection,
            BsonDocument innerCmd,
            String fingerprint) {
        if (innerCmd == null) {
            return false;
        }
        return submitIfEligible(rawDatabase, collection, () -> innerCmd, fingerprint);
    }

    /**
     * Zero-allocation-when-dropped overload accepting a lazy {@code innerCmdSupplier} invoked only
     * after all backpressure gates pass.
     *
     * @since 0.5.0
     */
    public boolean submitIfEligible(
            MongoDatabase rawDatabase,
            String collection,
            Supplier<BsonDocument> innerCmdSupplier,
            String fingerprint) {
        return submitIfEligible(rawDatabase, collection, innerCmdSupplier, fingerprint, null);
    }

    /**
     * Zero-allocation-when-dropped overload passing already-analyzed {@link MongoOperationInfo} so
     * the async explain pipeline can synthesize concrete ESR {@code createIndex(...)} DDL and
     * detect {@code FETCH}-over-{@code IXSCAN} missing-{@code _id: 0} covered-query opportunities
     * without re-parsing BSON.
     *
     * @since 0.6.0
     */
    public boolean submitIfEligible(
            MongoDatabase rawDatabase,
            String collection,
            Supplier<BsonDocument> innerCmdSupplier,
            MongoOperationInfo opInfo) {
        if (opInfo == null) {
            return false;
        }
        return submitIfEligible(rawDatabase, collection, innerCmdSupplier, opInfo.shapeFingerprint(), opInfo);
    }

    private boolean submitIfEligible(
            MongoDatabase rawDatabase,
            String collection,
            Supplier<BsonDocument> innerCmdSupplier,
            String fingerprint,
            MongoOperationInfo opInfo) {
        if (!isEnabled() || rawDatabase == null || innerCmdSupplier == null || fingerprint == null) {
            return false;
        }
        String dedupeKey = dedupeKeyFor(fingerprint, opInfo);
        // Gate 1: Dedupe cache by literal-free shape + sort fingerprint
        if (dedupeCache.getIfPresent(dedupeKey) != null) {
            metrics.record(Result.DROPPED_DEDUPE);
            return false;
        }
        // Gate 2: Probabilistic sampling
        if (config.sampleRate() < 1.0 && ThreadLocalRandom.current().nextDouble() >= config.sampleRate()) {
            metrics.record(Result.DROPPED_SAMPLE);
            return false;
        }
        // Gate 3: Concurrency semaphore (checked BEFORE rate limit so busy drops do not burn quota)
        if (!concurrencyGuard.tryAcquire()) {
            metrics.record(Result.DROPPED_BUSY);
            return false;
        }
        // Gate 4: Lock-free CAS per-minute rate limit
        if (!tryAcquireMinuteToken()) {
            concurrencyGuard.release();
            metrics.record(Result.DROPPED_RATE_LIMIT);
            return false;
        }
        // Atomic dedupe claim prevents concurrent stampede for identical shapes; invalidated on error/rejection.
        if (!dedupeCache.putIfAbsent(dedupeKey, Boolean.TRUE)) {
            releaseMinuteToken();
            concurrencyGuard.release();
            metrics.record(Result.DROPPED_DEDUPE);
            return false;
        }
        BsonDocument innerCmd;
        try {
            innerCmd = innerCmdSupplier.get();
        } catch (RuntimeException e) {
            dedupeCache.invalidate(dedupeKey);
            releaseMinuteToken();
            concurrencyGuard.release();
            return false;
        }
        if (innerCmd == null) {
            dedupeCache.invalidate(dedupeKey);
            releaseMinuteToken();
            concurrencyGuard.release();
            return false;
        }
        // Gate 5: Bounded daemon queue (roll back dedupe & minute token if rejected)
        try {
            executor.execute(() -> runExplain(rawDatabase, collection, innerCmd, fingerprint, opInfo));
            metrics.record(Result.SUBMITTED);
            return true;
        } catch (RejectedExecutionException rejected) {
            dedupeCache.invalidate(dedupeKey);
            releaseMinuteToken();
            concurrencyGuard.release();
            metrics.record(Result.DROPPED_BUSY);
            return false;
        }
    }

    static String dedupeKeyFor(String fingerprint, MongoOperationInfo opInfo) {
        if (opInfo == null || opInfo.sortFields().isEmpty()) {
            return fingerprint;
        }
        StringBuilder sb = new StringBuilder(fingerprint.length() + 32);
        sb.append(fingerprint).append("|s:");
        for (int i = 0; i < opInfo.sortFields().size() && i < MAX_ESR_KEYS; i++) {
            if (i > 0) {
                sb.append(',');
            }
            MongoSortField sf = opInfo.sortFields().get(i);
            sb.append(sanitizeIdent(sf.field())).append(':').append(sf.direction());
        }
        return sb.toString();
    }

    private void runExplain(
            MongoDatabase rawDatabase,
            String collection,
            BsonDocument innerCmd,
            String fingerprint,
            MongoOperationInfo opInfo) {
        try {
            BsonDocument explainCmd = new BsonDocument()
                    .append("explain", innerCmd)
                    .append("verbosity", new BsonString("queryPlanner"))
                    .append("maxTimeMS", new BsonInt64(config.maxTime().toMillis()));
            BsonDocument result = rawDatabase.runCommand(explainCmd, BsonDocument.class);
            List<Finding> findings = analyzeExplainDocument(collection, result, opInfo, fingerprint);
            if (!findings.isEmpty()) {
                publisher.publish(findings);
            } else {
                metrics.record(Result.OK);
            }
        } catch (RuntimeException e) {
            metrics.record(Result.ERROR);
            LOG.debug("Async MongoDB QUERY_PLANNER explain skipped/failed for collection '{}': {}",
                    sanitizeLog(collection), sanitizeLog(e.getMessage()));
        } finally {
            concurrencyGuard.release();
        }
    }

    /**
     * Analyzes a MongoDB {@code QUERY_PLANNER} explain document enriched with optional
     * {@link MongoOperationInfo} IR to emit {@code COLLSCAN}, {@code IN_MEMORY_SORT},
     * {@code MONGO_OPT_ESR_VIOLATION}, and {@code MONGO_OPT_UNCOVERED_MISSING_ID_EXCLUSION} findings.
     *
     * @since 0.6.0
     */
    public List<Finding> analyzeExplainDocument(
            String collection,
            BsonDocument explainDoc,
            MongoOperationInfo opInfo,
            String fingerprint) {
        ExplainSignals signals = MongoExplainPlanInspector.inspect(explainDoc);
        List<Finding> findings = new ArrayList<>();
        Instant now = Instant.now(clock);
        String safeColl = sanitizeLog(collection);
        Optional<String> esrDdl = suggestEsrIndexDdl(collection, opInfo);

        if (signals.hasCollscan()) {
            metrics.record(Result.COLLSCAN);
            String suggestion = esrDdl
                    .map(ddl -> "Recommended ESR index: " + ddl)
                    .orElse("Create a compound index aligned with the filter and sort fields (ESR rule)");
            findings.add(new Finding(
                    RULE_COLLSCAN,
                    Severity.WARN,
                    Mode.OBSERVE,
                    fingerprint,
                    "MongoDB QUERY_PLANNER selected COLLSCAN (full collection scan) on collection '"
                            + safeColl + "'",
                    suggestion,
                    null,
                    now,
                    MongoGuardViolationException.ENGINE));
        }

        if (signals.hasInMemorySort()) {
            metrics.record(Result.IN_MEMORY_SORT);
            String suggestion = esrDdl
                    .map(ddl -> "Recommended ESR index: " + ddl)
                    .orElse("Extend an index to cover the sort key (Equality -> Sort -> Range)");
            findings.add(new Finding(
                    RULE_IN_MEMORY_SORT,
                    Severity.WARN,
                    Mode.OBSERVE,
                    fingerprint,
                    "MongoDB QUERY_PLANNER requires a blocking in-memory SORT on collection '"
                            + safeColl + "'",
                    suggestion,
                    null,
                    now,
                    MongoGuardViolationException.ENGINE));

            if (!signals.hasCollscan()
                    && !signals.ixscanKeyPattern().isEmpty()
                    && esrDdl.isPresent()
                    && isEsrOrderMismatch(signals.ixscanKeyPattern(), opInfo)) {
                metrics.record(Result.MONGO_ESR_VIOLATION);
                findings.add(new Finding(
                        RULE_ESR_VIOLATION,
                        Severity.WARN,
                        Mode.OBSERVE,
                        fingerprint,
                        "MongoDB IXSCAN key order " + formatKeyPattern(signals.ixscanKeyPattern())
                                + " on collection '" + safeColl
                                + "' violates ESR (Equality -> Sort -> Range), forcing an in-memory SORT",
                        "Replace or complement with ESR-ordered index: " + esrDdl.get(),
                        null,
                        now,
                        MongoGuardViolationException.ENGINE));
            }
        }

        if (signals.hasFetchOverIxscan()
                && !signals.hasProjectionCovered()
                && !signals.ixscanMultiKey()
                && isUncoveredMissingIdExclusion(signals.ixscanKeyPattern(), opInfo)) {
            metrics.record(Result.MONGO_UNCOVERED_ID);
            findings.add(new Finding(
                    RULE_UNCOVERED_MISSING_ID_EXCLUSION,
                    Severity.INFO,
                    Mode.OBSERVE,
                    fingerprint,
                    "Query on collection '" + safeColl + "' executes FETCH over IXSCAN even though "
                            + "index keys " + formatKeyPattern(signals.ixscanKeyPattern())
                            + " already cover all projected fields, because '_id' is implicitly included",
                    "Exclude '_id' in projection (e.g. Projections.excludeId() / { _id: 0 }) to unlock "
                            + "a covered query (PROJECTION_COVERED, totalDocsExamined: 0)",
                    null,
                    now,
                    MongoGuardViolationException.ENGINE));
        }

        return findings;
    }

    /**
     * Synthesizes a MongoDB ESR ({@code Equality -> Sort -> Range}) {@code createIndex(...)}
     * recommendation from literal-free {@link MongoOperationInfo} IR.
     *
     * @since 0.6.0
     */
    public static Optional<String> suggestEsrIndexDdl(String collection, MongoOperationInfo opInfo) {
        if (collection == null || collection.isBlank() || opInfo == null) {
            return Optional.empty();
        }
        if (opInfo.hasOptimizerFlag(MongoOperationInfo.FLAG_HAS_TEXT_OR_GEO)) {
            return Optional.empty();
        }
        String safeColl = sanitizeIdent(collection);
        if (safeColl.isEmpty()) {
            return Optional.empty();
        }
        LinkedHashMap<String, Integer> keys = new LinkedHashMap<>();
        // 1. E (Equality)
        for (String eq : opInfo.equalityFilterFields()) {
            if (keys.size() >= MAX_ESR_KEYS) {
                break;
            }
            String safeField = sanitizeIdent(eq);
            if (!safeField.isEmpty() && !"_id".equals(safeField)) {
                keys.putIfAbsent(safeField, 1);
            }
        }
        // 2. S (Sort) — skip fields already pinned by equality
        for (MongoSortField sf : opInfo.sortFields()) {
            if (keys.size() >= MAX_ESR_KEYS) {
                break;
            }
            String safeField = sanitizeIdent(sf.field());
            if (!safeField.isEmpty() && !"_id".equals(safeField)) {
                keys.putIfAbsent(safeField, sf.direction());
            }
        }
        // 3. R (Range)
        for (String r : opInfo.rangeFilterFields()) {
            if (keys.size() >= MAX_ESR_KEYS) {
                break;
            }
            String safeField = sanitizeIdent(r);
            if (!safeField.isEmpty() && !"_id".equals(safeField)) {
                keys.putIfAbsent(safeField, 1);
            }
        }
        if (keys.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of("db." + safeColl + ".createIndex(" + formatKeyPattern(keys) + ")");
    }

    private static boolean isEsrOrderMismatch(Map<String, Integer> ixscanKeys, MongoOperationInfo opInfo) {
        if (opInfo == null || opInfo.sortFields().isEmpty() || ixscanKeys.isEmpty()) {
            return false;
        }
        List<String> expectedOrder = new ArrayList<>();
        for (String eq : opInfo.equalityFilterFields()) {
            if (!"_id".equals(eq) && !expectedOrder.contains(eq)) {
                expectedOrder.add(eq);
            }
        }
        for (MongoSortField sf : opInfo.sortFields()) {
            if (!"_id".equals(sf.field()) && !expectedOrder.contains(sf.field())) {
                expectedOrder.add(sf.field());
            }
        }
        if (expectedOrder.isEmpty()) {
            return false;
        }
        List<String> actualKeys = new ArrayList<>(ixscanKeys.keySet());
        // Check if actual IXSCAN places a range field BEFORE a sort field, or misses a sort field after equality.
        int eqCount = 0;
        for (String eq : opInfo.equalityFilterFields()) {
            if (!"_id".equals(eq)) {
                eqCount++;
            }
        }
        if (actualKeys.size() < expectedOrder.size()) {
            return true;
        }
        for (int i = 0; i < eqCount && i < actualKeys.size(); i++) {
            if (!opInfo.equalityFilterFields().contains(actualKeys.get(i))) {
                return true;
            }
        }
        int sortIdx = eqCount;
        for (MongoSortField sf : opInfo.sortFields()) {
            if ("_id".equals(sf.field()) || opInfo.equalityFilterFields().contains(sf.field())) {
                continue;
            }
            if (sortIdx >= actualKeys.size() || !actualKeys.get(sortIdx).equals(sf.field())) {
                return true;
            }
            sortIdx++;
        }
        return false;
    }

    private static boolean isUncoveredMissingIdExclusion(
            Map<String, Integer> ixscanKeys, MongoOperationInfo opInfo) {
        if (opInfo == null || ixscanKeys.isEmpty()) {
            return false;
        }
        if (!opInfo.hasExplicitProjection() || !opInfo.isInclusionProjection()) {
            return false;
        }
        if (opInfo.hasOptimizerFlag(MongoOperationInfo.FLAG_EXPLICIT_ID_INCLUDE)
                || opInfo.hasOptimizerFlag(MongoOperationInfo.FLAG_EXPLICIT_ID_EXCLUDE)
                || opInfo.hasOptimizerFlag(MongoOperationInfo.FLAG_PROJECTION_HAS_COMPUTED_EXPR)) {
            return false;
        }
        if (ixscanKeys.containsKey("_id")) {
            return false;
        }
        boolean hasAnyProjected = false;
        for (String field : opInfo.projectedFields()) {
            if ("_id".equals(field)) {
                continue;
            }
            // Dotted embedded paths cannot be proven coverable without verifying non-array ancestry.
            if (field.indexOf('.') >= 0) {
                return false;
            }
            hasAnyProjected = true;
            if (!ixscanKeys.containsKey(field)) {
                return false;
            }
        }
        return hasAnyProjected;
    }

    private static String formatKeyPattern(Map<String, Integer> keys) {
        StringBuilder sb = new StringBuilder("{ ");
        boolean first = true;
        for (Map.Entry<String, Integer> e : keys.entrySet()) {
            if (!first) {
                sb.append(", ");
            }
            first = false;
            sb.append('"').append(sanitizeIdent(e.getKey())).append("\": ").append(e.getValue());
        }
        sb.append(" }");
        return sb.toString();
    }

    private static String sanitizeIdent(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        StringBuilder out = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length() && out.length() < 64; i++) {
            char c = trimmed.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '_' || c == '.' || c == '-') {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String sanitizeLog(String raw) {
        if (raw == null) {
            return "";
        }
        int max = Math.min(raw.length(), 200);
        StringBuilder sb = new StringBuilder(max);
        for (int i = 0; i < max; i++) {
            char c = raw.charAt(i);
            sb.append((Character.isISOControl(c) || c == '\u2028' || c == '\u2029') ? ' ' : c);
        }
        return sb.toString();
    }

    private boolean tryAcquireMinuteToken() {
        long currentMinute = clock.millis() / 60_000L;
        while (true) {
            long prev = rateLimitState.get();
            long prevMin = prev >>> 32;
            int prevCount = (int) prev;
            long next;
            if (prevMin != currentMinute) {
                next = (currentMinute << 32) | 1L;
            } else if (prevCount >= config.maxPerMinute()) {
                return false;
            } else {
                next = (currentMinute << 32) | ((prevCount + 1L) & 0xFFFF_FFFFL);
            }
            if (rateLimitState.compareAndSet(prev, next)) {
                return true;
            }
        }
    }

    private void releaseMinuteToken() {
        long currentMinute = clock.millis() / 60_000L;
        while (true) {
            long prev = rateLimitState.get();
            long prevMin = prev >>> 32;
            int prevCount = (int) prev;
            if (prevMin != currentMinute || prevCount <= 0) {
                return;
            }
            long next = (prevMin << 32) | ((prevCount - 1L) & 0xFFFF_FFFFL);
            if (rateLimitState.compareAndSet(prev, next)) {
                return;
            }
        }
    }

    @Override
    public void close() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }
}
