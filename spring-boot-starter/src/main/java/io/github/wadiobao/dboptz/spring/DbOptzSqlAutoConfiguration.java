package io.github.wadiobao.dboptz.spring;

import io.github.wadiobao.dboptz.jdbc.proxy.SmartDataSourceProxy;
import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzRule;
import io.github.wadiobao.dboptz.kernel.api.OptzRuleContributor;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory;
import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.metrics.MicrometerOptzMetrics;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.dialect.GenericSqlDialect;
import io.github.wadiobao.dboptz.sql.api.dialect.SqlDialect;
import io.github.wadiobao.dboptz.sql.api.dialect.SqlDialectLoader;
import io.github.wadiobao.dboptz.sql.api.pack.RulePack;
import io.github.wadiobao.dboptz.sql.api.pack.RulePackLoader;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.api.parse.SqlParserBackend;
import io.github.wadiobao.dboptz.sql.api.parse.SqlStatementParser;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
import io.github.wadiobao.dboptz.sql.rule.guard.MultiStatementRule;
import io.github.wadiobao.dboptz.sql.rule.guard.ReadOnlyGuardRule;
import io.github.wadiobao.dboptz.sql.rule.guard.WriteWithoutWhereRule;
import io.github.wadiobao.dboptz.sql.rule.lint.FunctionOnIndexedColumnRule;
import io.github.wadiobao.dboptz.sql.rule.lint.ImplicitTypeCastRule;
import io.github.wadiobao.dboptz.sql.rule.lint.IndexLeftmostPrefixRule;
import io.github.wadiobao.dboptz.sql.rule.lint.LargeInListRule;
import io.github.wadiobao.dboptz.sql.rule.lint.LargeOffsetRule;
import io.github.wadiobao.dboptz.sql.rule.lint.LeadingWildcardRule;
import io.github.wadiobao.dboptz.sql.rule.lint.SelectStarRule;
import io.github.wadiobao.dboptz.sql.rule.lint.UnboundedSelectRule;
import io.github.wadiobao.dboptz.sql.rule.lint.UnindexedForeignKeyRule;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayConfigurationCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Relational SQL / JDBC Spring Boot auto-configuration for {@code db-optz}.
 *
 * <p>Runs after {@link DbOptzKernelAutoConfiguration} whenever {@link DataSource} is on the
 * classpath, wiring {@link ParserConfig}, {@link SqlStatementParser}, {@link RuleRegistry}
 * (auto-discovering {@link RulePack} modules under {@code db-optz.packs.*}),
 * {@link DbOptzDataSourceBeanPostProcessor}, {@link DbOptzActuatorEndpoint}
 * ({@code /actuator/dboptz}), parser cache metrics binding, and Flyway DataSource unwrapping.
 *
 * @since 0.5.0
 */
@AutoConfiguration(after = DbOptzKernelAutoConfiguration.class)
@ConditionalOnClass(name = {
        "javax.sql.DataSource",
        "io.github.wadiobao.dboptz.jdbc.proxy.SmartDataSourceProxy",
        "io.github.wadiobao.dboptz.sql.engine.RuleEngine"
})
@ConditionalOnProperty(prefix = "db-optz", name = "enabled", havingValue = "true", matchIfMissing = true)
public class DbOptzSqlAutoConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(DbOptzSqlAutoConfiguration.class);
    static final String READ_ONLY_RULE_ID = "GUARD_READ_ONLY";

    @Bean
    @ConditionalOnMissingBean
    public ParserConfig dbOptzParserConfig(DbOptzProperties properties) {
        SqlDialect sqlDialect = resolveSqlDialect(properties.getDialect());
        return SqlPropertiesMapper.toParserConfig(properties.getParser()).withDialect(sqlDialect);
    }

    private static SqlDialect resolveSqlDialect(String configuredDialect) {
        String key = configuredDialect == null ? "auto" : configuredDialect.trim().toLowerCase(Locale.ROOT);
        if (key.isEmpty() || "auto".equals(key)) {
            return SqlDialectLoader.defaultDialect();
        }
        return SqlDialectLoader.findById(key).orElse(GenericSqlDialect.INSTANCE);
    }

    @Bean
    @ConditionalOnMissingBean
    public SqlStatementParser dbOptzSqlParser(
            ParserConfig parserConfig,
            ObjectProvider<SqlParserBackend> backendProvider,
            ObjectProvider<OptzCacheFactory> cacheFactoryProvider) {
        SqlParserBackend backend = backendProvider.getIfAvailable(CachingSqlParser::discoverDefaultBackend);
        OptzCacheFactory cacheFactory = cacheFactoryProvider.getIfAvailable(OptzCacheFactory::defaultFactory);
        return new CachingSqlParser(parserConfig, backend, cacheFactory);
    }

    record DiscoveredRulePacks(Map<String, RulePack> packs) {
    }

    @Bean
    DiscoveredRulePacks dbOptzDiscoveredRulePacks(ObjectProvider<RulePack> packBeansProvider) {
        return new DiscoveredRulePacks(discoverPacks(packBeansProvider));
    }

    @Bean
    @ConditionalOnMissingBean
    public RuleRegistry dbOptzRuleRegistry(
            DbOptzProperties properties,
            ModeResolver modeResolver,
            ObjectProvider<SqlRule> customRulesProvider,
            DiscoveredRulePacks discoveredRulePacks) {
        Map<String, SqlRule> byId = new LinkedHashMap<>();
        register(byId, new MultiStatementRule(properties.isStrictSemicolon()));
        if (properties.isReadOnly() || isReadOnlyConfiguredInRules(properties, modeResolver)) {
            register(byId, new ReadOnlyGuardRule());
        }
        register(byId, new WriteWithoutWhereRule());
        register(byId, new SelectStarRule());
        register(byId, new LeadingWildcardRule());
        register(byId, new LargeOffsetRule(properties.getLint().getLargeOffset()));
        register(byId, new FunctionOnIndexedColumnRule());
        register(byId, new ImplicitTypeCastRule());
        register(byId, new IndexLeftmostPrefixRule());
        register(byId, new UnboundedSelectRule(properties.getLint().getUnboundedSelectRows()));
        register(byId, new UnindexedForeignKeyRule());
        register(byId, new LargeInListRule(properties.getLint().getLargeInList()));

        Map<String, RulePack> packs = discoveredRulePacks.packs();
        Map<String, Map<String, Object>> effectivePackConfigs = resolvePackConfigs(properties);
        for (Map.Entry<String, RulePack> entry : packs.entrySet()) {
            String packId = entry.getKey();
            RulePack pack = entry.getValue();
            Map<String, Object> rawCfg = effectivePackConfigs.get(packId);
            RulePackConfig cfg = rawCfg == null ? RulePackConfig.EMPTY : new RulePackConfig(rawCfg);
            List<SqlRule> packRules = pack.createRules(cfg);
            if (packRules != null && !packRules.isEmpty()) {
                for (SqlRule rule : packRules) {
                    register(byId, rule);
                    if (rule.category() == RuleCategory.GUARD && modeResolver.modeOf(rule) != Mode.ENFORCE) {
                        LOG.warn("security pack rule '{}' is registered in {} mode (non-blocking) — "
                                + "set db-optz.rules.{}=ENFORCE when ready to block",
                                rule.id(), modeResolver.modeOf(rule), rule.id());
                    }
                }
                LOG.info("registered {} rule(s) from db-optz pack '{}' ({})",
                        packRules.size(), packId, pack.displayName());
            }
        }

        for (String configuredPackId : effectivePackConfigs.keySet()) {
            if (!packs.containsKey(configuredPackId)) {
                LOG.warn("db-optz.packs.{} is configured, but no RulePack with id '{}' was found on the classpath "
                        + "(add io.github.wadiobao:db-optz-pack-{})",
                        configuredPackId, configuredPackId, configuredPackId);
            }
        }

        customRulesProvider.orderedStream().forEach(rule -> byId.put(rule.id(), rule));
        return new RuleRegistry(new ArrayList<>(byId.values()));
    }

    @Bean
    OptzRuleContributor dbOptzSqlRuleContributor(
            RuleRegistry registry,
            DiscoveredRulePacks discoveredRulePacks) {
        Set<String> knownRuleIds = new TreeSet<>();
        for (SqlRule rule : registry.rules()) {
            knownRuleIds.add(rule.id().toUpperCase(Locale.ROOT));
        }
        knownRuleIds.add(READ_ONLY_RULE_ID);
        for (RulePack pack : discoveredRulePacks.packs().values()) {
            for (String id : pack.knownRuleIds()) {
                if (id != null && !id.isBlank()) {
                    knownRuleIds.add(id.trim().toUpperCase(Locale.ROOT));
                }
            }
        }
        List<OptzRule> activeRules = List.copyOf(registry.rules());
        Set<String> knownCopy = Set.copyOf(knownRuleIds);
        return new OptzRuleContributor() {
            @Override
            public String engine() {
                return "sql";
            }

            @Override
            public List<OptzRule> rules() {
                return activeRules;
            }

            @Override
            public Set<String> knownRuleIds() {
                return knownCopy;
            }
        };
    }

    @Bean
    public static DbOptzDataSourceBeanPostProcessor dbOptzDataSourceBeanPostProcessor(
            ObjectProvider<DbOptzProperties> propertiesProvider,
            ObjectProvider<SqlStatementParser> parserProvider,
            ObjectProvider<RuleRegistry> registryProvider,
            ObjectProvider<ModeResolver> modeResolverProvider,
            ObjectProvider<RuntimeControl> runtimeControlProvider,
            ObjectProvider<FindingPublisher> publisherProvider,
            ObjectProvider<ExplainMetrics> explainMetricsProvider,
            ObjectProvider<EvaluationMetrics> evaluationMetricsProvider,
            ObjectProvider<OptzCacheFactory> cacheFactoryProvider) {
        return new DbOptzDataSourceBeanPostProcessor(
                propertiesProvider,
                parserProvider,
                registryProvider,
                modeResolverProvider,
                runtimeControlProvider,
                publisherProvider,
                explainMetricsProvider,
                evaluationMetricsProvider,
                cacheFactoryProvider);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = {
            "io.micrometer.core.instrument.MeterRegistry",
            "io.github.wadiobao.dboptz.metrics.MicrometerOptzMetrics"
    })
    static class ParserCacheMetricsBindingConfiguration {

        @Bean
        SmartInitializingSingleton dbOptzBindParserCacheMetrics(
                ObjectProvider<MicrometerOptzMetrics> metricsProvider,
                ObjectProvider<SqlStatementParser> parserProvider) {
            return () -> {
                MicrometerOptzMetrics metrics = metricsProvider.getIfAvailable();
                SqlStatementParser parser = parserProvider.getIfAvailable();
                if (metrics != null && parser != null) {
                    metrics.bindParserCache(parser);
                }
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({Flyway.class, FlywayConfigurationCustomizer.class})
    static class FlywayMigrationConfiguration {

        @Bean
        FlywayConfigurationCustomizer dbOptzFlywayDataSourceUnwrapper(DbOptzProperties properties) {
            return configuration -> {
                if (!properties.getDatasource().isUnwrapForMigrations()) {
                    return;
                }
                DataSource ds = configuration.getDataSource();
                if (ds instanceof SmartDataSourceProxy proxy) {
                    configuration.dataSource(proxy.delegate());
                    LOG.info("unwrapped SmartDataSourceProxy for Flyway migrations");
                }
            };
        }
    }

    private static Map<String, RulePack> discoverPacks(ObjectProvider<RulePack> packBeansProvider) {
        Map<String, RulePack> packs = new LinkedHashMap<>();
        for (RulePack pack : RulePackLoader.discover()) {
            packs.put(pack.id().toLowerCase(Locale.ROOT), pack);
        }
        packBeansProvider.orderedStream().forEach(pack -> {
            if (pack != null && pack.id() != null && !pack.id().isBlank()) {
                packs.put(pack.id().toLowerCase(Locale.ROOT), pack);
            }
        });
        return packs;
    }

    private static Map<String, Map<String, Object>> resolvePackConfigs(DbOptzProperties properties) {
        Map<String, Map<String, Object>> merged = new LinkedHashMap<>();
        if (properties.getPacks() != null) {
            for (Map.Entry<String, Map<String, Object>> entry : properties.getPacks().entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    merged.put(entry.getKey().trim().toLowerCase(Locale.ROOT), new LinkedHashMap<>(entry.getValue()));
                }
            }
        }
        return merged;
    }

    private static boolean isReadOnlyConfiguredInRules(DbOptzProperties properties, ModeResolver modeResolver) {
        Mode fromResolver = modeResolver.configuredOverrides().get(READ_ONLY_RULE_ID);
        if (fromResolver != null && fromResolver != Mode.OFF) {
            return true;
        }
        if (properties.getRules() != null) {
            for (Map.Entry<String, Mode> entry : properties.getRules().entrySet()) {
                if (entry.getKey() != null
                        && READ_ONLY_RULE_ID.equalsIgnoreCase(entry.getKey().trim())
                        && entry.getValue() != null
                        && entry.getValue() != Mode.OFF) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void register(Map<String, SqlRule> byId, SqlRule rule) {
        byId.put(rule.id(), rule);
    }
}
