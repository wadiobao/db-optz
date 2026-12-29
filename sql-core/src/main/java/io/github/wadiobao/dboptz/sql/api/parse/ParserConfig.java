package io.github.wadiobao.dboptz.sql.api.parse;

import io.github.wadiobao.dboptz.sql.api.dialect.SqlDialect;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Immutable limits and settings governing SQL parsing and statement caching.
 *
 * <p>Lives in the public {@code api.parse} package so callers and Spring Boot auto-configuration
 * never depend on {@code io.github.wadiobao.dboptz.sql.internal.*}.
 *
 * @param maxSqlLength           longest SQL text accepted for parsing; longer texts fail fast with
 *                               {@link io.github.wadiobao.dboptz.kernel.api.ParseStatus#TOO_LONG}
 * @param parseTimeout           total wall-clock budget allowed to parse a single SQL text
 * @param cacheMaxWeight         maximum cache weight measured in characters of cached SQL text
 * @param cacheExpireAfterAccess how long an idle parsed summary remains cached
 * @param pureFunctions          case-insensitive allow-list of side-effect-free SQL functions;
 *                               functions outside this set mark a statement as possibly modifying
 * @param dialectKey             lowercase parser dialect key (e.g. {@code "postgresql"},
 *                               {@code "mysql"}, {@code "mariadb"}, {@code "generic"})
 * @since 0.4.0
 */
public record ParserConfig(
        int maxSqlLength,
        Duration parseTimeout,
        long cacheMaxWeight,
        Duration cacheExpireAfterAccess,
        Set<String> pureFunctions,
        String dialectKey) {

    /** Default parser dialect key preserving PostgreSQL compatibility. */
    public static final String DEFAULT_DIALECT_KEY = "postgresql";

    /**
     * Built-in functions known not to modify database state, used as the conservative default
     * allow-list for read-only and AI sandbox guards.
     */
    public static final Set<String> DEFAULT_PURE_FUNCTIONS = Set.copyOf(Arrays.asList(
            // aggregates
            "count", "sum", "avg", "min", "max", "bool_and", "bool_or", "string_agg", "array_agg",
            // window functions
            "row_number", "rank", "dense_rank", "ntile", "lag", "lead", "first_value", "last_value",
            // text
            "lower", "upper", "initcap", "length", "char_length", "substr", "substring", "trim", "ltrim",
            "rtrim", "btrim", "concat", "concat_ws", "replace", "left", "right", "position", "strpos",
            "lpad", "rpad", "repeat", "reverse", "split_part", "to_char",
            // numeric
            "abs", "ceil", "ceiling", "floor", "round", "trunc", "mod", "power", "sqrt", "sign",
            "greatest", "least",
            // null handling
            "coalesce", "nullif",
            // date and time (no side effects)
            "now", "current_date", "current_timestamp", "date_trunc", "date_part", "extract", "age",
            "to_date", "to_timestamp", "make_date",
            // set-returning helpers
            "generate_series", "unnest"));

    /**
     * Validates all limits and normalises pure function names and dialect key to lowercase.
     *
     * @throws IllegalArgumentException if a limit is not positive
     */
    public ParserConfig {
        if (maxSqlLength <= 0) {
            throw new IllegalArgumentException("maxSqlLength must be positive");
        }
        Objects.requireNonNull(parseTimeout, "parseTimeout");
        if (parseTimeout.isZero() || parseTimeout.isNegative()) {
            throw new IllegalArgumentException("parseTimeout must be positive");
        }
        if (cacheMaxWeight <= 0) {
            throw new IllegalArgumentException("cacheMaxWeight must be positive");
        }
        Objects.requireNonNull(cacheExpireAfterAccess, "cacheExpireAfterAccess");
        Objects.requireNonNull(pureFunctions, "pureFunctions");
        if (pureFunctions != DEFAULT_PURE_FUNCTIONS) {
            pureFunctions = pureFunctions.stream()
                    .map(name -> name.toLowerCase(Locale.ROOT))
                    .collect(Collectors.toUnmodifiableSet());
        }
        dialectKey = (dialectKey == null || dialectKey.isBlank())
                ? DEFAULT_DIALECT_KEY
                : dialectKey.trim().toLowerCase(Locale.ROOT);
    }

    /** Backward-compatible 5-arg constructor defaulting to {@link #DEFAULT_DIALECT_KEY}. */
    public ParserConfig(
            int maxSqlLength,
            Duration parseTimeout,
            long cacheMaxWeight,
            Duration cacheExpireAfterAccess,
            Set<String> pureFunctions) {
        this(maxSqlLength, parseTimeout, cacheMaxWeight, cacheExpireAfterAccess,
                pureFunctions, DEFAULT_DIALECT_KEY);
    }

    /** Creates a configuration with {@link #DEFAULT_PURE_FUNCTIONS} and {@link #DEFAULT_DIALECT_KEY}. */
    public ParserConfig(
            int maxSqlLength,
            Duration parseTimeout,
            long cacheMaxWeight,
            Duration cacheExpireAfterAccess) {
        this(maxSqlLength, parseTimeout, cacheMaxWeight, cacheExpireAfterAccess,
                DEFAULT_PURE_FUNCTIONS, DEFAULT_DIALECT_KEY);
    }

    /**
     * Returns production-oriented default limits (100 KB max SQL, 2 s parse budget, ~8 MB weight
     * cache, 1 h idle expiry).
     *
     * @return default {@link ParserConfig}
     */
    public static ParserConfig defaults() {
        return new ParserConfig(100_000, Duration.ofSeconds(2), 8_000_000L, Duration.ofHours(1));
    }

    /**
     * Returns a copy whose pure-function allow-list also contains {@code extra}.
     *
     * @param extra additional side-effect-free function names; never {@code null}
     * @return new configuration with merged pure functions
     */
    public ParserConfig withPureFunctions(Collection<String> extra) {
        Objects.requireNonNull(extra, "extra");
        Set<String> merged = new HashSet<>(pureFunctions);
        merged.addAll(extra);
        return new ParserConfig(maxSqlLength, parseTimeout, cacheMaxWeight, cacheExpireAfterAccess,
                merged, dialectKey);
    }

    /**
     * Returns a copy configured with the given parser dialect key (for example {@code "postgresql"},
     * {@code "mysql"}, {@code "mariadb"}, or {@code "generic"}).
     *
     * @param dialectKey parser dialect key; {@code null} or blank defaults to {@link #DEFAULT_DIALECT_KEY}
     * @return new configuration with updated dialect key
     * @since 0.5.0
     */
    public ParserConfig withDialectKey(String dialectKey) {
        return new ParserConfig(maxSqlLength, parseTimeout, cacheMaxWeight, cacheExpireAfterAccess,
                pureFunctions, dialectKey);
    }

    /**
     * Returns a copy configured with {@link SqlDialect#parserDialectKey()}.
     *
     * @param dialect active SQL dialect; never {@code null}
     * @return new configuration with updated dialect key
     * @since 0.5.0
     */
    public ParserConfig withDialect(SqlDialect dialect) {
        Objects.requireNonNull(dialect, "dialect");
        return withDialectKey(dialect.parserDialectKey());
    }
}
