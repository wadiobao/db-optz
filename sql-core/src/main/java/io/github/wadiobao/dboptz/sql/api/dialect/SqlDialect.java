package io.github.wadiobao.dboptz.sql.api.dialect;

import io.github.wadiobao.dboptz.sql.api.ParamType;
import java.util.List;
import java.util.Set;

/**
 * Service Provider Interface (SPI) encapsulating dialect-specific SQL rules, DDL syntax,
 * type-coercion rules, system catalogs, and parser hints.
 *
 * <p>Implementations are discovered via {@link java.util.ServiceLoader} (see
 * {@link SqlDialectLoader}) and must be stateless and thread-safe.
 *
 * @since 0.5.0
 */
public interface SqlDialect {

    /**
     * Stable lowercase identifier of the dialect (for example {@code "postgresql"},
     * {@code "mysql"}, {@code "generic"}).
     */
    String id();

    /** Human-readable database name used in findings and suggestions. */
    default String displayName() {
        return id();
    }

    /**
     * Discovery priority when multiple dialects are on the classpath. Higher wins as default
     * fallback when no product name is supplied.
     */
    default int priority() {
        return 0;
    }

    /**
     * Returns {@code true} if this dialect matches the JDBC
     * {@link java.sql.DatabaseMetaData#getDatabaseProductName()} value.
     */
    boolean matchesProductName(String databaseProductName);

    /**
     * Returns a key mapping to the underlying parser backend's dialect mode (for example
     * {@code "postgresql"}, {@code "mysql"}, {@code "oracle"}, {@code "sqlserver"}, {@code "generic"}).
     */
    default String parserDialectKey() {
        return id();
    }

    /**
     * Returns {@code true} when comparing a column of {@code columnDataType} against a bound
     * parameter or literal of {@code suppliedParamType} triggers an index-breaking implicit cast
     * or type mismatch in this SQL engine.
     */
    boolean isIndexBreakingCast(String columnDataType, ParamType suppliedParamType);

    /**
     * Returns {@code true} when joining two columns of {@code leftColumnType} and
     * {@code rightColumnType} triggers a cross-family implicit cast that prevents index usage
     * (for example {@code varchar} joined against {@code bigint} or {@code uuid}).
     *
     * <p>Engine-safe promotions (such as PostgreSQL {@code integer = bigint} via cross-type
     * {@code integer_ops}, or {@code varchar = text}) must return {@code false}.
     *
     * @since 0.6.0
     */
    default boolean areIncompatibleJoinTypes(String leftColumnType, String rightColumnType) {
        return false;
    }

    /**
     * Formats an online/safe {@code CREATE INDEX} suggestion for {@code tableName} and
     * {@code columns} (for example {@code CREATE INDEX CONCURRENTLY ...} on PostgreSQL).
     */
    String createIndexDdl(String tableName, List<String> columns);

    /**
     * Returns a dialect-appropriate recommendation when an {@code IN (...)} list exceeds the
     * configured item threshold.
     */
    String largeInListSuggestion();

    /** Lowercase system catalog schema names blocked in AI / Text-to-SQL sandbox mode. */
    Set<String> systemCatalogSchemas();

    /** Lowercase system catalog table prefixes blocked in AI / Text-to-SQL sandbox mode. */
    Set<String> systemCatalogTablePrefixes();

    /** Lowercase set-returning, sleep, or side-effecting functions blocked in sandbox mode. */
    Set<String> amplifyingFunctions();

    /**
     * Lowercase aggregate functions whose result depends on input row ordering, preventing
     * {@code ORDER BY} stripping from child subqueries.
     */
    Set<String> orderSensitiveAggregates();

    /** Whether quoted identifiers preserve exact case (ANSI SQL / PostgreSQL = {@code true}). */
    default boolean preservesQuotedCase() {
        return true;
    }

    /** Identifier quote character ({@code '"'} for ANSI/PostgreSQL, {@code '`'} for MySQL). */
    default char quoteChar() {
        return '"';
    }

    /** Whether this engine supports binding an array parameter via {@code = ANY(?)}. */
    default boolean supportsArrayAnyBinding() {
        return false;
    }
}
