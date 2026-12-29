package io.github.wadiobao.dboptz.sql.api.metadata;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable metadata for a single table column, including optional {@code @sqloptz:*} semantic
 * tags extracted from database column comments ({@code pg_description}).
 *
 * @param name         normalised lowercase column name; never {@code null}
 * @param dataType     database type name (for example {@code integer}, {@code text}); never {@code null}
 * @param nullable     {@code true} if the column accepts {@code NULL}
 * @param semanticTags semantic tags parsed from column comments; never {@code null}
 * @since 0.1.0
 */
public record ColumnMetadata(
        String name,
        String dataType,
        boolean nullable,
        Map<String, String> semanticTags) {

    public ColumnMetadata {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(dataType, "dataType");
        semanticTags = semanticTags == null ? Map.of() : Map.copyOf(semanticTags);
    }

    /** Backward-compatible 3-arg constructor without semantic tags. */
    public ColumnMetadata(String name, String dataType, boolean nullable) {
        this(name, dataType, nullable, Map.of());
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
}
