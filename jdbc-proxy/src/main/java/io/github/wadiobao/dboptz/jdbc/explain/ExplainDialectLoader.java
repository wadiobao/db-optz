package io.github.wadiobao.dboptz.jdbc.explain;

import java.sql.Connection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Discovers {@link ExplainDialect} implementations via {@link ServiceLoader}.
 *
 * @since 0.5.0
 */
public final class ExplainDialectLoader {

    /** No-op fallback returning {@link ExplainDialect.ExplainOutcome#unsupported()}. */
    public static final ExplainDialect NOOP = new ExplainDialect() {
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
        public ExplainOutcome explain(Connection conn, String sql, int timeoutSeconds) {
            return ExplainOutcome.unsupported();
        }
    };

    private static final class Holder {
        static final List<ExplainDialect> DISCOVERED = ServiceLoader.load(ExplainDialect.class).stream()
                .map(ServiceLoader.Provider::get)
                .sorted(Comparator.comparingInt(ExplainDialect::priority).reversed()
                        .thenComparing(ExplainDialect::dialectId))
                .toList();
    }

    private ExplainDialectLoader() {
    }

    /** Discovers all registered {@link ExplainDialect} providers ordered by descending priority (cached). */
    public static List<ExplainDialect> discoverAll() {
        return Holder.DISCOVERED;
    }

    /** Returns the highest-priority discovered dialect, or {@link #NOOP} if none is present. */
    public static ExplainDialect defaultDialect() {
        List<ExplainDialect> dialects = discoverAll();
        return dialects.isEmpty() ? NOOP : dialects.get(0);
    }

    /** Looks up a discovered dialect by case-insensitive {@link ExplainDialect#dialectId()}. */
    public static Optional<ExplainDialect> findById(String dialectId) {
        if (dialectId == null || dialectId.isBlank()) {
            return Optional.empty();
        }
        String target = dialectId.trim();
        for (ExplainDialect dialect : discoverAll()) {
            if (dialect.dialectId().equalsIgnoreCase(target)) {
                return Optional.of(dialect);
            }
        }
        return Optional.empty();
    }

    /** Detects the first dialect matching {@code databaseProductName}, or {@link #NOOP}. */
    public static ExplainDialect detectByProductName(String databaseProductName) {
        if (databaseProductName == null || databaseProductName.isBlank()) {
            return defaultDialect();
        }
        for (ExplainDialect dialect : discoverAll()) {
            if (dialect.matches(databaseProductName)) {
                return dialect;
            }
        }
        return NOOP;
    }
}
