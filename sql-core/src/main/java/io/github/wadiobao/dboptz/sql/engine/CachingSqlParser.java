package io.github.wadiobao.dboptz.sql.engine;

import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import io.github.wadiobao.dboptz.kernel.engine.Fingerprints;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;
import io.github.wadiobao.dboptz.kernel.api.cache.CacheStatsSnapshot;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCache;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.api.parse.SqlParserBackend;
import io.github.wadiobao.dboptz.sql.api.parse.SqlStatementParser;
import io.github.wadiobao.dboptz.sql.internal.parse.JSqlParserBackend;
import java.util.Comparator;
import java.util.Objects;
import java.util.ServiceLoader;

/**
 * Standard {@link SqlStatementParser} combining length/blank guards, weight-bounded caching via
 * {@link OptzCache}, and pluggable SQL parsing via {@link SqlParserBackend}.
 *
 * <p>Uses {@link ServiceLoader} discovery (highest {@link SqlParserBackend#priority()} wins) with
 * fallback to the built-in JSqlParser backend when created via {@link #create(ParserConfig)}.
 *
 * @since 0.4.0
 */
public final class CachingSqlParser implements SqlStatementParser {

    /**
     * Fixed per-entry object overhead (bytes) included when cacheMaxWeight >= 4096, accounting
     * for {@link SqlStatementInfo} AST summary collections alongside the raw SQL key.
     */
    private static final int ENTRY_OVERHEAD_WEIGHT = 2_048;

    private static final class DefaultBackendHolder {
        static final SqlParserBackend INSTANCE = ServiceLoader.load(SqlParserBackend.class).stream()
                .map(ServiceLoader.Provider::get)
                .max(Comparator.comparingInt(SqlParserBackend::priority))
                .orElse(JSqlParserBackend.INSTANCE);
    }

    private final ParserConfig config;
    private final SqlParserBackend backend;
    private final OptzCache<String, SqlStatementInfo> cache;

    /**
     * Creates a parser with explicit backend and cache factory.
     *
     * @param config       parser limits and pure-function allow-list; never {@code null}
     * @param backend      uncached SQL parser backend; never {@code null}
     * @param cacheFactory cache factory used to construct the weight-bounded summary cache; never {@code null}
     */
    public CachingSqlParser(
            ParserConfig config,
            SqlParserBackend backend,
            OptzCacheFactory cacheFactory) {
        this.config = Objects.requireNonNull(config, "config");
        this.backend = Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(cacheFactory, "cacheFactory");
        long maxWeight = config.cacheMaxWeight();
        this.cache = cacheFactory.createWeightBounded(
                maxWeight,
                maxWeight >= 4_096L
                        ? sql -> ENTRY_OVERHEAD_WEIGHT + Math.min(sql.length(), 1_000_000) * 2
                        : String::length,
                config.cacheExpireAfterAccess(),
                true);
    }

    /**
     * Creates a parser using the highest-priority {@link SqlParserBackend} discovered via
     * {@link ServiceLoader} (or the built-in JSqlParser backend if none is registered) and the
     * default Caffeine cache factory.
     *
     * @param config parser limits; never {@code null}
     * @return ready-to-use thread-safe parser
     */
    public static CachingSqlParser create(ParserConfig config) {
        return new CachingSqlParser(config, discoverDefaultBackend(), OptzCacheFactory.defaultFactory());
    }

    /**
     * Creates a parser using a specific {@link SqlParserBackend} and the default cache factory.
     *
     * @param config  parser limits; never {@code null}
     * @param backend parser backend; never {@code null}
     * @return ready-to-use thread-safe parser
     */
    public static CachingSqlParser create(ParserConfig config, SqlParserBackend backend) {
        return new CachingSqlParser(config, backend, OptzCacheFactory.defaultFactory());
    }

    /**
     * Discovers the highest-priority {@link SqlParserBackend} via {@link ServiceLoader}, falling
     * back to the built-in JSqlParser backend when no external backend is present.
     *
     * @return selected {@link SqlParserBackend}; never {@code null}
     */
    public static SqlParserBackend discoverDefaultBackend() {
        return DefaultBackendHolder.INSTANCE;
    }

    /**
     * Zero-hash fast-path lookup returning the cached SHA-256 fingerprint when {@code sql} is
     * already present in the summary cache, or {@code null} on cache miss.
     */
    String cachedFingerprintIfPresent(String sql) {
        if (sql == null || sql.isBlank() || sql.length() > config.maxSqlLength()) {
            return null;
        }
        SqlStatementInfo cached = cache.getIfPresent(sql);
        return cached != null ? cached.fingerprint() : null;
    }

    /**
     * Returns the identifier of the active {@link SqlParserBackend}.
     *
     * @return backend name (e.g. {@code "jsqlparser"})
     */
    public String backendName() {
        return backend.name();
    }

    @Override
    public SqlStatementInfo parse(String sql) {
        if (sql == null || sql.isBlank()) {
            return SqlStatementInfo.failed(ParseStatus.FAILED, "empty sql");
        }
        if (sql.length() > config.maxSqlLength()) {
            return SqlStatementInfo.failed(ParseStatus.TOO_LONG,
                    "sql longer than " + config.maxSqlLength() + " characters");
        }
        SqlStatementInfo cached = cache.getIfPresent(sql);
        if (cached != null) {
            return cached;
        }
        SqlStatementInfo parsed = parseUncached(sql);
        // Never cache transient TIMEOUT results: doing so under expireAfterAccess would poison
        // legitimate queries into permanent fail-closed DoS whenever retries keep refreshing TTL.
        if (parsed.status() != ParseStatus.TIMEOUT) {
            cache.put(sql, parsed);
        }
        return parsed;
    }

    @Override
    public CacheStatsSnapshot cacheStats() {
        return cache.stats();
    }

    /** Applies pending cache maintenance; primarily used by tests. */
    public void cleanUp() {
        cache.cleanUp();
    }

    private SqlStatementInfo parseUncached(String sql) {
        String fingerprint = Fingerprints.hash(sql);
        try {
            SqlStatementInfo info = backend.parseUncached(sql, fingerprint, config);
            if (info == null) {
                return SqlStatementInfo.failed(ParseStatus.FAILED, "backend returned null", fingerprint);
            }
            return info;
        } catch (RuntimeException | StackOverflowError e) {
            return SqlStatementInfo.failed(
                    ParseStatus.FAILED,
                    e.getClass().getSimpleName(),
                    fingerprint);
        }
    }
}
