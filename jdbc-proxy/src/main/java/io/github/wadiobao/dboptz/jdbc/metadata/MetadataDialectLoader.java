package io.github.wadiobao.dboptz.jdbc.metadata;

import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.sql.Connection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Discovers {@link MetadataDialect} implementations via {@link ServiceLoader}.
 *
 * @since 0.5.0
 */
public final class MetadataDialectLoader {

    /** No-op fallback used when no dialect module is present on the classpath. */
    public static final MetadataDialect NOOP = new MetadataDialect() {
        @Override
        public String dialectId() {
            return "generic";
        }

        @Override
        public int priority() {
            return -100;
        }

        @Override
        public boolean matches(String databaseProductName) {
            return false;
        }

        @Override
        public Optional<TableMetadata> loadTable(Connection conn, String explicitSchema, String table) {
            return Optional.empty();
        }
    };

    private static final class Holder {
        static final List<MetadataDialect> DISCOVERED = ServiceLoader.load(MetadataDialect.class).stream()
                .map(ServiceLoader.Provider::get)
                .sorted(Comparator.comparingInt(MetadataDialect::priority).reversed()
                        .thenComparing(MetadataDialect::dialectId))
                .toList();
    }

    private MetadataDialectLoader() {
    }

    /** Discovers all registered {@link MetadataDialect} providers ordered by descending priority (cached). */
    public static List<MetadataDialect> discoverAll() {
        return Holder.DISCOVERED;
    }

    /** Returns the highest-priority discovered dialect, or {@link #NOOP} if none is present. */
    public static MetadataDialect defaultDialect() {
        List<MetadataDialect> dialects = discoverAll();
        return dialects.isEmpty() ? NOOP : dialects.get(0);
    }

    /** Looks up a discovered dialect by case-insensitive {@link MetadataDialect#dialectId()}. */
    public static Optional<MetadataDialect> findById(String dialectId) {
        if (dialectId == null || dialectId.isBlank()) {
            return Optional.empty();
        }
        String target = dialectId.trim();
        for (MetadataDialect dialect : discoverAll()) {
            if (dialect.dialectId().equalsIgnoreCase(target)) {
                return Optional.of(dialect);
            }
        }
        return Optional.empty();
    }

    /** Detects the first dialect matching {@code databaseProductName}, or {@link #NOOP}. */
    public static MetadataDialect detectByProductName(String databaseProductName) {
        if (databaseProductName == null || databaseProductName.isBlank()) {
            return defaultDialect();
        }
        for (MetadataDialect dialect : discoverAll()) {
            if (dialect.matches(databaseProductName)) {
                return dialect;
            }
        }
        return NOOP;
    }
}
