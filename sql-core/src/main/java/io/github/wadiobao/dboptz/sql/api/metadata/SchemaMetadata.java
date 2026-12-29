package io.github.wadiobao.dboptz.sql.api.metadata;

import java.util.Optional;

/**
 * Read-only, thread-safe lookup of database schema metadata (tables, columns, indexes) used by
 * metadata-aware rules.
 *
 * <p>Implementations must be non-throwing (returning {@link Optional#empty()} on lookup failures)
 * so advisory {@link io.github.wadiobao.dboptz.kernel.api.RuleCategory#LINT} rules fail open and never
 * disrupt application queries.
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface SchemaMetadata {

    /** A metadata provider that knows nothing about the schema. */
    SchemaMetadata EMPTY = (schema, table) -> Optional.empty();

    /**
     * Looks up metadata for a table.
     *
     * @param schema schema name, or {@code null} to resolve via the database's search path
     * @param table  table name; never {@code null}
     * @return table metadata if known, or {@link Optional#empty()}
     */
    Optional<TableMetadata> findTable(String schema, String table);

    /**
     * Looks up metadata for a table name that may optionally be schema-qualified
     * (for example {@code public.users} or {@code users}).
     *
     * @param qualifiedOrUnqualified table name; may be {@code null}
     * @return table metadata if known, or {@link Optional#empty()}
     */
    default Optional<TableMetadata> findTable(String qualifiedOrUnqualified) {
        if (qualifiedOrUnqualified == null || qualifiedOrUnqualified.isBlank()) {
            return Optional.empty();
        }
        String trimmed = qualifiedOrUnqualified.trim();
        int lastDot = trimmed.lastIndexOf('.');
        if (lastDot > 0 && lastDot < trimmed.length() - 1) {
            String tablePart = trimmed.substring(lastDot + 1);
            String prefix = trimmed.substring(0, lastDot);
            // Handle 3-part catalog.schema.table by extracting the schema segment before the last dot
            int prevDot = prefix.lastIndexOf('.');
            String schemaPart = prevDot >= 0 ? prefix.substring(prevDot + 1) : prefix;
            return findTable(stripQuotes(schemaPart), stripQuotes(tablePart));
        }
        return findTable(null, stripQuotes(trimmed));
    }

    private static String stripQuotes(String part) {
        String p = part.trim();
        if (p.length() >= 2 && p.startsWith("\"") && p.endsWith("\"")) {
            return p.substring(1, p.length() - 1);
        }
        return p;
    }
}
