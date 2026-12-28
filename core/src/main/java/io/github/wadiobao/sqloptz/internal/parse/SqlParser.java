package io.github.wadiobao.sqloptz.internal.parse;

import io.github.wadiobao.sqloptz.api.SqlStatementInfo;
import io.github.wadiobao.sqloptz.api.cache.CacheStatsSnapshot;
import io.github.wadiobao.sqloptz.api.cache.SqlOptzCacheFactory;
import io.github.wadiobao.sqloptz.api.parse.SqlStatementParser;
import io.github.wadiobao.sqloptz.engine.CachingSqlParser;
import java.util.Objects;

/**
 * Compatibility facade over {@link CachingSqlParser} and {@link JSqlParserBackend}.
 *
 * <p>Prefer {@link SqlStatementParser} and {@link CachingSqlParser} in new code so callers remain
 * decoupled from the {@code internal.parse} package.
 *
 * @since 0.1.0
 */
public final class SqlParser implements SqlStatementParser {

    private final CachingSqlParser delegate;

    /**
     * Creates a parser using the public {@link io.github.wadiobao.sqloptz.api.parse.ParserConfig}.
     *
     * @param config limits for length, parse time and cache; never {@code null}
     */
    public SqlParser(io.github.wadiobao.sqloptz.api.parse.ParserConfig config) {
        this(config, SqlOptzCacheFactory.defaultFactory());
    }

    /**
     * Creates a parser using the legacy {@link ParserConfig} for backward compatibility.
     *
     * @param config legacy parser configuration; never {@code null}
     */
    @SuppressWarnings("deprecation")
    public SqlParser(ParserConfig config) {
        this(Objects.requireNonNull(config, "config").toApiConfig(), SqlOptzCacheFactory.defaultFactory());
    }

    /**
     * Creates a parser with a custom {@link SqlOptzCacheFactory} (for deterministic tests or custom caches).
     */
    SqlParser(io.github.wadiobao.sqloptz.api.parse.ParserConfig config, SqlOptzCacheFactory cacheFactory) {
        this.delegate = new CachingSqlParser(
                Objects.requireNonNull(config, "config"),
                JSqlParserBackend.INSTANCE,
                Objects.requireNonNull(cacheFactory, "cacheFactory"));
    }

    @Override
    public SqlStatementInfo parse(String sql) {
        return delegate.parse(sql);
    }

    @Override
    public CacheStatsSnapshot cacheStats() {
        return delegate.cacheStats();
    }

    /** Applies pending cache maintenance; used by tests. */
    void cleanUp() {
        delegate.cleanUp();
    }

    /** True if a semicolon appears anywhere except as the last non-blank character. */
    static boolean hasInteriorSemicolon(String sql) {
        return JSqlParserBackend.hasInteriorSemicolon(sql);
    }
}
