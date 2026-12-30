package io.github.wadiobao.dboptz.mongo.api.pack;

import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import java.util.List;
import java.util.Set;

/**
 * Service Provider Interface (SPI) for pluggable MongoDB domain rule packs (for example
 * {@code db-optz-pack-saas} or {@code db-optz-pack-ai-sandbox}).
 *
 * <p>Implementations register via
 * {@code META-INF/services/io.github.wadiobao.dboptz.mongo.api.pack.MongoRulePack} and are
 * auto-discovered by {@link MongoRulePackLoader} without requiring any modifications to
 * {@code db-optz-mongo} or {@code db-optz-spring-boot-starter}.
 *
 * @since 0.5.0
 */
public interface MongoRulePack {

    /** Stable lowercase pack identifier (e.g. {@code "saas"}, {@code "ai-sandbox"}). */
    String id();

    /** Human-readable display name for startup logs and diagnostics. */
    String displayName();

    /**
     * Instantiates the MongoDB rules belonging to this pack for the given configuration.
     *
     * @param mongoConfig active MongoDB engine configuration
     * @param packConfig  optional {@code db-optz.packs.<id>.*} property map (never {@code null})
     * @return immutable list of rules to register (may be empty if the pack is disabled)
     */
    List<MongoRule> createRules(MongoConfig mongoConfig, RulePackConfig packConfig);

    /**
     * Returns all rule IDs known to this pack (even when disabled) so configuration validation and
     * {@code /actuator/dboptz} recognize them without false typo errors.
     */
    Set<String> knownRuleIds();
}
