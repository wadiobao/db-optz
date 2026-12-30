package io.github.wadiobao.dboptz.kernel.api;

import java.util.List;
import java.util.Set;

/**
 * Engine-agnostic SPI exposing active {@link OptzRule} descriptors and all recognized rule IDs
 * from a database adapter (such as {@code "sql"}, {@code "mongodb"}, or {@code "redis"}) to
 * shared startup configuration validation and runtime control endpoints.
 *
 * @since 0.5.0
 */
public interface OptzRuleContributor {

    /**
     * Lowercase engine identifier (for example {@code "sql"}, {@code "mongodb"}, {@code "redis"}).
     *
     * @return non-null, non-blank engine identifier
     */
    String engine();

    /**
     * Currently active rules registered for this adapter.
     *
     * @return immutable list of active rules
     */
    List<OptzRule> rules();

    /**
     * All valid uppercase rule IDs recognized by this adapter, including optional disabled rules,
     * lifecycle monitors, and asynchronous explain rules so configuration typos fail fast without
     * rejecting intentionally disabled rules.
     *
     * @return immutable set of recognized rule IDs
     */
    Set<String> knownRuleIds();
}
