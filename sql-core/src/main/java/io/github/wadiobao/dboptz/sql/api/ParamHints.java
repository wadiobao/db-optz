package io.github.wadiobao.dboptz.sql.api;

import java.util.Map;
import java.util.Set;

/**
 * Lightweight, literal-free hints about bound {@link java.sql.PreparedStatement} parameters.
 *
 * <p>Allows lint rules such as {@code LINT_LEADING_WILDCARD}, {@code LINT_LARGE_OFFSET}, and
 * {@code LINT_IMPLICIT_TYPE_CAST} to inspect parameterised queries ({@code WHERE email LIKE ?},
 * {@code LIMIT ? OFFSET ?}, {@code WHERE phone = ?}) without ever retaining sensitive string or
 * business literals in memory or logs.
 *
 * @param leadingWildcardParamIndexes 1-based JDBC parameter indexes whose bound string value
 *                                    starts with {@code %}; never {@code null}, unmodifiable
 * @param numericParamValues          1-based JDBC parameter indexes bound to integer/long values
 *                                    (used for {@code OFFSET ?}); never {@code null}, unmodifiable
 * @param paramTypes                  1-based JDBC parameter indexes mapped to their coarse
 *                                    {@link ParamType}; never {@code null}, unmodifiable
 * @since 0.1.0
 */
public record ParamHints(
        Set<Integer> leadingWildcardParamIndexes,
        Map<Integer, Long> numericParamValues,
        Map<Integer, ParamType> paramTypes) {

    /** Shared empty instance for statements without bound parameter hints. */
    public static final ParamHints EMPTY = new ParamHints(Set.of(), Map.of(), Map.of());

    public ParamHints {
        leadingWildcardParamIndexes = Set.copyOf(leadingWildcardParamIndexes);
        numericParamValues = Map.copyOf(numericParamValues);
        paramTypes = Map.copyOf(paramTypes);
    }

    /**
     * Backward-compatible constructor without parameter type metadata.
     *
     * @param leadingWildcardParamIndexes 1-based leading-wildcard indexes
     * @param numericParamValues          1-based numeric values
     */
    public ParamHints(Set<Integer> leadingWildcardParamIndexes, Map<Integer, Long> numericParamValues) {
        this(leadingWildcardParamIndexes, numericParamValues, Map.of());
    }

    /**
     * Tells whether the bound string at 1-based {@code paramIndex} started with {@code %}.
     *
     * @param paramIndex 1-based JDBC parameter index
     * @return {@code true} if the parameter is a leading-wildcard pattern
     */
    public boolean isLeadingWildcard(int paramIndex) {
        return leadingWildcardParamIndexes.contains(paramIndex);
    }

    /**
     * Returns the numeric value bound at 1-based {@code paramIndex}, or {@code null} if not numeric.
     *
     * @param paramIndex 1-based JDBC parameter index
     * @return bound numeric value, or {@code null}
     */
    public Long numericValue(int paramIndex) {
        return numericParamValues.get(paramIndex);
    }

    /**
     * Returns the coarse {@link ParamType} bound at 1-based {@code paramIndex}, or {@code null}
     * if unknown.
     *
     * @param paramIndex 1-based JDBC parameter index
     * @return bound parameter type category, or {@code null}
     * @since 0.3.0
     */
    public ParamType paramType(int paramIndex) {
        return paramTypes.get(paramIndex);
    }
}
