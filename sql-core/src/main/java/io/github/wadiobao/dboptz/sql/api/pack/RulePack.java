package io.github.wadiobao.dboptz.sql.api.pack;

import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import java.util.List;
import java.util.Set;

/**
 * Plugin SPI for domain-specific rule packs (such as Fintech, Multi-tenant SaaS, AI / Text-to-SQL
 * Sandbox, E-commerce, or Healthcare).
 *
 * <p>Rule packs depend solely on {@code sql-optz-core} and register themselves via standard Java
 * {@link java.util.ServiceLoader} ({@code META-INF/services/io.github.wadiobao.dboptz.sql.api.pack.RulePack}),
 * enabling zero-glue discovery in plain Java, Quarkus, Micronaut, and Spring Boot
 * ({@code sql-optz.packs.<id>.*}).
 *
 * @since 0.4.0
 */
public interface RulePack {

    /**
     * Returns the stable lowercase pack identifier matching configuration namespace
     * {@code sql-optz.packs.<id>.*} (for example {@code "fintech"}, {@code "saas"},
     * {@code "ai-sandbox"}).
     *
     * @return non-blank lowercase identifier
     */
    String id();

    /**
     * Returns a concise human-readable display name for logs and diagnostics.
     *
     * @return non-blank display name
     */
    String displayName();

    /**
     * Instantiates the rules enabled by {@code config}.
     *
     * <p>Packs should return an empty list when {@code config} does not activate any of their
     * rules so merely placing a pack JAR on the classpath stays safe and opt-in unless explicitly
     * configured.
     *
     * @param config pack-scoped configuration map; never {@code null}
     * @return immutable or mutable list of rules to register; never {@code null}
     */
    List<SqlRule> createRules(RulePackConfig config);

    /**
     * Returns all rule IDs that this pack can emit, used for startup typo validation and Actuator
     * runtime-override allow-listing.
     *
     * @return set of uppercase rule identifiers; never {@code null}
     */
    default Set<String> knownRuleIds() {
        return Set.of();
    }
}
