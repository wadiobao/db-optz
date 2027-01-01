package io.github.wadiobao.dboptz.jdbc.metadata;

import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Service Provider Interface (SPI) for dialect-specific JDBC schema catalog extraction.
 *
 * <p>Decouples {@link JdbcMetadataExtractor}'s SWR caching, non-blocking refresh pool, and pinned
 * security-tag store from vendor-specific system catalogs (such as PostgreSQL {@code pg_catalog},
 * MySQL {@code information_schema}, or Oracle {@code ALL_TAB_COLUMNS}).
 *
 * @since 0.5.0
 */
public interface MetadataDialect {

    /**
     * A pre-warmed table entry produced by {@link #bulkLoadTaggedTables(Connection, int)}.
     *
     * @param metadata                  extracted table metadata; never {@code null}
     * @param eligibleForUnqualifiedKey {@code true} if this table lives in the active schema search
     *                                  path and may populate the unqualified {@code table} cache key
     */
    record WarmedTable(TableMetadata metadata, boolean eligibleForUnqualifiedKey) {
        public WarmedTable {
            Objects.requireNonNull(metadata, "metadata");
        }
    }

    /** Stable lowercase dialect identifier (e.g. {@code "postgresql"}, {@code "mysql"}). */
    String dialectId();

    /** Discovery priority (higher wins as default fallback when no product name is known). */
    default int priority() {
        return 0;
    }

    /** Returns {@code true} if this dialect handles {@code databaseProductName}. */
    boolean matches(String databaseProductName);

    /**
     * Extracts metadata for a single table using {@code conn}.
     *
     * @param conn           active JDBC connection; never {@code null}
     * @param explicitSchema optional lowercase schema name, or {@code null} to resolve via search path
     * @param table          lowercase table name; never {@code null}
     * @return extracted metadata, or {@link Optional#empty()} if the table does not exist
     * @throws SQLException on transient or catalog query errors (callers will not negative-cache)
     */
    Optional<TableMetadata> loadTable(Connection conn, String explicitSchema, String table) throws SQLException;

    /**
     * Optional startup bulk discovery of tables carrying {@code @dboptz:*} / {@code @sqloptz:*}
     * semantic comments. Results should be ordered by search-path priority ascending so the
     * first eligible table deterministically wins unqualified cache keys.
     *
     * @param conn      active JDBC connection; never {@code null}
     * @param maxTables maximum number of tables to return
     * @return ordered list of warmed tables; empty if unsupported or none found
     * @throws SQLException on catalog errors
     */
    default List<WarmedTable> bulkLoadTaggedTables(Connection conn, int maxTables) throws SQLException {
        return List.of();
    }

    /**
     * Optional one-time lookup of the session's sort/hash memory budget in bytes (for example
     * PostgreSQL {@code work_mem}) used by EXPLAIN disk-spill heuristics.
     *
     * @param conn active JDBC connection; never {@code null}
     * @return memory limit in bytes, or {@code -1L} if unsupported or unavailable
     * @since 0.6.0
     */
    default long queryWorkMemBytes(Connection conn) {
        return -1L;
    }
}
