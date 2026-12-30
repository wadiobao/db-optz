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
import io.github.wadiobao.dboptz.mongo.explain.MongoExplainPlanInspector.ExplainSignals;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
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
 * funnel (shape dedupe cache, probabilistic sampling, lock-free CAS per-minute rate limit,
 * concurrency semaphore, and bounded daemon executor).
 *
 * <p>Stateless with respect to {@code MongoClient} to avoid circular Spring dependencies: callers
 * pass the unwrapped raw {@link MongoDatabase} delegate per submission so background explain
 * commands never recurse back through the proxy and never execute queries ({@code queryPlanner}
 * verbosity + explicit {@code maxTimeMS}).
 *
 * @since 0.5.0
 */
public final class MongoAsyncExplainAnalyzer implements AutoCloseable {

    /** Rule ID emitted when {@code QUERY_PLANNER} chooses a full collection scan ({@code COLLSCAN}). */
    public static final String RULE_COLLSCAN = "MONGO_LINT_COLLSCAN";
    /** Rule ID emitted when {@code QUERY_PLANNER} requires a blocking in-memory {@code SORT}. */
    public static final String RULE_IN_MEMORY_SORT = "MONGO_LINT_IN_MEMORY_SORT";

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
        OptzCacheFactory cf = cacheFactory == null ? OptzCacheFactory.defaultFactory() : cacheFactory;
        this.dedupeCache = cf.createSizeBounded(this.config.dedupeMaxEntries(), this.config.dedupeTtl(), false);
        this.concurrencyGuard = new Semaphore(this.config.maxConcurrent());
        this.executor = this.config.enabled()
                ? new ThreadPoolExecutor(
                        1,
                        this.config.maxConcurrent(),
                        30L,
                        TimeUnit.SECONDS,
                        new ArrayBlockingQueue<>(this.config.queueCapacity()),
                        r -> {
                            Thread t = new Thread(r, "db-optz-mongo-explain");
                            t.setDaemon(true);
                            return t;
                        },
                        new ThreadPoolExecutor.AbortPolicy())
                : null;
    }

    /** Returns {@code true} when background {@code QUERY_PLANNER} explain analysis is enabled. */
    public boolean isEnabled() {
        return config.enabled() && executor != null;
    }

    /**
     * Submits a {@code find} or read-only {@code aggregate} command for asynchronous
     * {@code QUERY_PLANNER} inspection if all 5 backpressure gates pass.
     *
     * @param rawDatabase unwrapped raw {@link MongoDatabase} delegate (never a proxy)
     * @param collection  target collection name
     * @param innerCmd    MongoDB command document ({@code {find: ..., filter: ..., sort: ...}} or
     *                    {@code {aggregate: ..., pipeline: [...], cursor: {}}})
     * @param fingerprint literal-free BSON shape fingerprint used for deduplication and findings
     * @return {@code true} if accepted for background execution, {@code false} if dropped by a gate
     */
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
     * Zero-allocation-when-dropped overload accepting a lazy {@code innerCmdSupplier} that is only
     * invoked after the analyzer is confirmed enabled and all backpressure gates have passed.
     *
     * @since 0.5.0
     */
    public boolean submitIfEligible(
            MongoDatabase rawDatabase,
            String collection,
            Supplier<BsonDocument> innerCmdSupplier,
            String fingerprint) {
        if (!isEnabled() || rawDatabase == null || innerCmdSupplier == null || fingerprint == null) {
            return false;
        }
        // Gate 1: Dedupe cache by literal-free shape fingerprint
        if (dedupeCache.getIfPresent(fingerprint) != null) {
            metrics.record(Result.DROPPED_DEDUPE);
            return false;
        }
        // Gate 2: Probabilistic sampling
        if (config.sampleRate() < 1.0 && ThreadLocalRandom.current().nextDouble() >= config.sampleRate()) {
            metrics.record(Result.DROPPED_SAMPLE);
            return false;
        }
        // Gate 3: Lock-free CAS per-minute rate limit
        if (!tryAcquireMinuteToken()) {
            metrics.record(Result.DROPPED_RATE_LIMIT);
            return false;
        }
        // Gate 4: Concurrency semaphore
        if (!concurrencyGuard.tryAcquire()) {
            metrics.record(Result.DROPPED_BUSY);
            return false;
        }
        BsonDocument innerCmd;
        try {
            innerCmd = innerCmdSupplier.get();
        } catch (RuntimeException e) {
            concurrencyGuard.release();
            return false;
        }
        if (innerCmd == null) {
            concurrencyGuard.release();
            return false;
        }
        dedupeCache.put(fingerprint, Boolean.TRUE);
        // Gate 5: Bounded daemon queue
        try {
            executor.execute(() -> runExplain(rawDatabase, collection, innerCmd, fingerprint));
            metrics.record(Result.SUBMITTED);
            return true;
        } catch (RejectedExecutionException rejected) {
            concurrencyGuard.release();
            metrics.record(Result.DROPPED_BUSY);
            return false;
        }
    }

    private void runExplain(
            MongoDatabase rawDatabase,
            String collection,
            BsonDocument innerCmd,
            String fingerprint) {
        try {
            BsonDocument explainCmd = new BsonDocument()
                    .append("explain", innerCmd)
                    .append("verbosity", new BsonString("queryPlanner"))
                    .append("maxTimeMS", new BsonInt64(config.maxTime().toMillis()));
            BsonDocument result = rawDatabase.runCommand(explainCmd, BsonDocument.class);
            ExplainSignals signals = MongoExplainPlanInspector.inspect(result);

            boolean anySignal = false;
            if (signals.hasCollscan()) {
                anySignal = true;
                metrics.record(Result.COLLSCAN);
                publisher.publish(List.of(new Finding(
                        RULE_COLLSCAN,
                        Severity.WARN,
                        Mode.OBSERVE,
                        fingerprint,
                        "MongoDB QUERY_PLANNER selected COLLSCAN (full collection scan) on collection '"
                                + collection + "'",
                        "Create a compound index aligned with the filter and sort fields (ESR rule)",
                        null,
                        Instant.now(),
                        MongoGuardViolationException.ENGINE)));
            }
            if (signals.hasInMemorySort()) {
                anySignal = true;
                metrics.record(Result.IN_MEMORY_SORT);
                publisher.publish(List.of(new Finding(
                        RULE_IN_MEMORY_SORT,
                        Severity.WARN,
                        Mode.OBSERVE,
                        fingerprint,
                        "MongoDB QUERY_PLANNER requires a blocking in-memory SORT on collection '"
                                + collection + "'",
                        "Extend an index to cover the sort key (Equality -> Sort -> Range)",
                        null,
                        Instant.now(),
                        MongoGuardViolationException.ENGINE)));
            }
            if (!anySignal) {
                metrics.record(Result.OK);
            }
        } catch (RuntimeException e) {
            metrics.record(Result.ERROR);
            LOG.debug("Async MongoDB QUERY_PLANNER explain skipped/failed for collection '{}': {}",
                    collection, e.getMessage());
        } finally {
            concurrencyGuard.release();
        }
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

    @Override
    public void close() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }
}
