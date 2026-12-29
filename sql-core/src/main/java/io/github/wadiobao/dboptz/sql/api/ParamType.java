package io.github.wadiobao.dboptz.sql.api;

/**
 * High-level JDBC / SQL value type category used by {@link ParamHints} and
 * {@link ColumnComparisonRef} to detect index-breaking implicit type casts without storing
 * sensitive literal values.
 *
 * @since 0.3.0
 */
public enum ParamType {
    STRING,
    INTEGER,
    DECIMAL,
    BOOLEAN,
    UUID,
    DATE,
    TIME,
    TIMESTAMP,
    BYTES,
    OTHER
}
