package io.github.wadiobao.dboptz.sql.api.parse;

import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;

/**
 * SPI for uncached SQL parser backends (for example the built-in JSqlParser backend or an external
 * {@code libpg_query} JNI/FFM adapter).
 *
 * <p>Caching, length limits, and blank-input validation are handled by
 * {@link io.github.wadiobao.dboptz.sql.engine.CachingSqlParser}, so backend implementations focus
 * solely on translating validated SQL into {@link SqlStatementInfo}.
 *
 * <p>Custom backends can be injected explicitly or discovered via {@link java.util.ServiceLoader}
 * by registering {@code META-INF/services/io.github.wadiobao.dboptz.sql.api.parse.SqlParserBackend}.
 *
 * @since 0.4.0
 */
public interface SqlParserBackend {

    /**
     * Returns a short stable identifier for this backend (for example {@code "jsqlparser"} or
     * {@code "pg_query"}).
     *
     * @return non-blank backend name
     */
    String name();

    /**
     * Returns priority when multiple backends are discovered via {@link java.util.ServiceLoader};
     * higher values win. The built-in JSqlParser backend uses priority {@code 0}.
     *
     * @return selection priority
     */
    default int priority() {
        return 0;
    }

    /**
     * Parses a non-blank, length-validated SQL string within {@code config.parseTimeout()}.
     *
     * <p>Must never throw; failures must be returned via {@link SqlStatementInfo#failed} carrying
     * {@code fingerprint} and a literal-free message.
     *
     * @param sql         validated SQL text; never {@code null} or blank
     * @param fingerprint pre-computed SHA-256 fingerprint of {@code sql}; never {@code null}
     * @param config      active parser limits and pure-function allow-list; never {@code null}
     * @return immutable parsed summary; never {@code null}
     */
    SqlStatementInfo parseUncached(String sql, String fingerprint, ParserConfig config);
}
