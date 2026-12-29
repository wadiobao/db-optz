package io.github.wadiobao.dboptz.sql.api.parse;

import io.github.wadiobao.dboptz.kernel.api.cache.CacheStatsProvider;
import io.github.wadiobao.dboptz.kernel.api.cache.CacheStatsSnapshot;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;

/**
 * Public port for parsing SQL statements into immutable {@link SqlStatementInfo} summaries.
 *
 * <p>Decouples {@link io.github.wadiobao.dboptz.sql.engine.RuleEngine}, {@code jdbc-proxy},
 * telemetry adapters, and Spring Boot endpoints from concrete parser implementations so JSqlParser
 * can be swapped (for example to a {@code libpg_query} JNI/FFM backend) without breaking callers.
 *
 * @since 0.4.0
 */
public interface SqlStatementParser extends CacheStatsProvider {

    /**
     * Parses (or retrieves from cache) the immutable summary for {@code sql}.
     *
     * <p>Implementations must never throw; failures must be reported via
     * {@link SqlStatementInfo#failed(io.github.wadiobao.dboptz.kernel.api.ParseStatus, String)} without
     * embedding raw SQL literals in the failure message.
     *
     * @param sql SQL text to analyse; may be {@code null}
     * @return immutable summary; never {@code null}
     */
    SqlStatementInfo parse(String sql);

    /**
     * Returns cache statistics for this parser, or {@link CacheStatsSnapshot#EMPTY} if uncached.
     *
     * @return non-null statistics snapshot
     */
    @Override
    default CacheStatsSnapshot cacheStats() {
        return CacheStatsSnapshot.EMPTY;
    }
}
