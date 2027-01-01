package io.github.wadiobao.dboptz.sql.api.metadata;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable metadata for a single table column, including optional {@code @sqloptz:*} semantic
 * tags extracted from database column comments ({@code pg_description}) and optional planner
 * statistics ({@code pg_stats.avg_width} and SHA-256-hashed MCV frequencies so raw column values
 * are never retained in memory).
 *
 * @param name                     normalised lowercase column name; never {@code null}
 * @param dataType                 database type name (for example {@code integer}, {@code text}); never {@code null}
 * @param nullable                 {@code true} if the column accepts {@code NULL}
 * @param semanticTags             semantic tags parsed from column comments; never {@code null}
 * @param avgWidth                 average stored column width in bytes from {@code pg_stats.avg_width},
 *                                 or {@code -1} when unavailable
 * @param mostCommonValueHashFreqs map from SHA-256 hash of canonical literal value to observed
 *                                 frequency in {@code [0.0, 1.0]} from {@code pg_stats}; never {@code null}
 * @since 0.1.0
 */
public record ColumnMetadata(
        String name,
        String dataType,
        boolean nullable,
        Map<String, String> semanticTags,
        int avgWidth,
        Map<String, Double> mostCommonValueHashFreqs) {

    public ColumnMetadata {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(dataType, "dataType");
        semanticTags = semanticTags == null || semanticTags.isEmpty() ? Map.of() : Map.copyOf(semanticTags);
        mostCommonValueHashFreqs = mostCommonValueHashFreqs == null || mostCommonValueHashFreqs.isEmpty()
                ? Map.of() : Map.copyOf(mostCommonValueHashFreqs);
    }

    /** Backward-compatible 4-arg constructor without planner column statistics. */
    public ColumnMetadata(
            String name,
            String dataType,
            boolean nullable,
            Map<String, String> semanticTags) {
        this(name, dataType, nullable, semanticTags, -1, Map.of());
    }

    /** Backward-compatible 3-arg constructor without semantic tags or statistics. */
    public ColumnMetadata(String name, String dataType, boolean nullable) {
        this(name, dataType, nullable, Map.of(), -1, Map.of());
    }

    /**
     * Tells whether this column carries the given {@code @sqloptz:<tag>} semantic annotation.
     *
     * @param tag case-insensitive tag name (without the {@code @sqloptz:} prefix)
     * @return {@code true} if present
     * @since 0.4.0
     */
    public boolean hasSemanticTag(String tag) {
        return tag != null && semanticTags.containsKey(tag.toLowerCase(Locale.ROOT));
    }

    /**
     * Looks up the planner MCV frequency for a pre-hashed canonical literal value, or {@code null}
     * if the value is not in the cached MCV table.
     *
     * @param sha256Hash SHA-256 hex digest of the canonical literal string
     * @return observed frequency in {@code [0.0, 1.0]}, or {@code null} if absent
     * @since 0.6.0
     */
    public Double mostCommonValueFrequencyForHash(String sha256Hash) {
        if (sha256Hash == null || mostCommonValueHashFreqs.isEmpty()) {
            return null;
        }
        return mostCommonValueHashFreqs.get(sha256Hash);
    }
}
