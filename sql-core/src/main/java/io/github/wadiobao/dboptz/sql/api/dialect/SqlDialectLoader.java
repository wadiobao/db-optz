package io.github.wadiobao.dboptz.sql.api.dialect;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Discovers {@link SqlDialect} implementations via {@link ServiceLoader} and resolves the active
 * dialect by explicit ID or JDBC {@code DatabaseMetaData.getDatabaseProductName()}.
 *
 * @since 0.5.0
 */
public final class SqlDialectLoader {

    private static final class Holder {
        static final List<SqlDialect> DISCOVERED = ServiceLoader.load(SqlDialect.class).stream()
                .map(ServiceLoader.Provider::get)
                .sorted(Comparator.comparingInt(SqlDialect::priority).reversed()
                        .thenComparing(SqlDialect::id))
                .toList();
    }

    private SqlDialectLoader() {
    }

    /**
     * Discovers all {@link SqlDialect} implementations on the classpath, sorted by descending
     * {@link SqlDialect#priority()}. Cached after first load to avoid repeated classpath scans.
     */
    public static List<SqlDialect> discoverAll() {
        return Holder.DISCOVERED;
    }

    /**
     * Returns the highest-priority discovered dialect on the classpath, or
     * {@link GenericSqlDialect#INSTANCE} if no dialect module is present.
     */
    public static SqlDialect defaultDialect() {
        List<SqlDialect> dialects = discoverAll();
        return dialects.isEmpty() ? GenericSqlDialect.INSTANCE : dialects.get(0);
    }

    /**
     * Looks up a dialect by case-insensitive {@link SqlDialect#id()} (supports {@code "generic"}
     * as well as any discovered SPI dialect).
     */
    public static Optional<SqlDialect> findById(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        String norm = id.trim().toLowerCase(Locale.ROOT);
        if ("generic".equals(norm)) {
            return Optional.of(GenericSqlDialect.INSTANCE);
        }
        for (SqlDialect dialect : discoverAll()) {
            if (dialect.id().equalsIgnoreCase(norm)) {
                return Optional.of(dialect);
            }
        }
        return Optional.empty();
    }

    /**
     * Detects the first discovered {@link SqlDialect} matching {@code databaseProductName},
     * falling back to {@link GenericSqlDialect#INSTANCE} when none matches.
     */
    public static SqlDialect detectByProductName(String databaseProductName) {
        if (databaseProductName == null || databaseProductName.isBlank()) {
            return defaultDialect();
        }
        for (SqlDialect dialect : discoverAll()) {
            if (dialect.matchesProductName(databaseProductName)) {
                return dialect;
            }
        }
        return GenericSqlDialect.INSTANCE;
    }
}
