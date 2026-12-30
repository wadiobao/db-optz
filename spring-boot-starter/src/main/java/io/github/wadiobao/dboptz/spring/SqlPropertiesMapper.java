package io.github.wadiobao.dboptz.spring;

import io.github.wadiobao.dboptz.sql.api.TransactionMonitorConfig;
import io.github.wadiobao.dboptz.sql.api.explain.ExplainConfig;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;

/**
 * Isolated mapper converting pure-JDK {@link DbOptzProperties} nested blocks into SQL-core
 * configuration records.
 *
 * <p>Kept out of {@link DbOptzProperties} so NoSQL-only services without {@code db-optz-sql-core}
 * on the classpath can bind {@link DbOptzProperties} without triggering {@link NoClassDefFoundError}.
 */
final class SqlPropertiesMapper {

    private SqlPropertiesMapper() {
    }

    static ExplainConfig toExplainConfig(DbOptzProperties.Explain e) {
        return new ExplainConfig(
                e.isEnabled(),
                e.getMaxConcurrency(),
                e.getSampleRate(),
                e.getMaxPerMinute(),
                e.getDedupeTtl(),
                e.getMinRowsThreshold(),
                e.getStatementTimeout(),
                e.getHighCostSortThreshold(),
                e.getNestedLoopMinRows(),
                e.getStaleStatsDriftFactor());
    }

    static ParserConfig toParserConfig(DbOptzProperties.Parser p) {
        ParserConfig base = new ParserConfig(
                p.getMaxSqlLength(),
                p.getParseTimeout(),
                p.getCacheMaxWeight(),
                p.getCacheExpireAfterAccess());
        return p.getPureFunctions().isEmpty() ? base : base.withPureFunctions(p.getPureFunctions());
    }

    static TransactionMonitorConfig toTransactionMonitorConfig(DbOptzProperties.Transaction t) {
        return new TransactionMonitorConfig(
                t.isEnabled(),
                t.getNPlusOneThreshold(),
                t.getMaxDuration(),
                t.getMaxStatements());
    }
}
