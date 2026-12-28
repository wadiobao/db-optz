package io.github.wadiobao.sqloptz.spring;

import io.github.wadiobao.sqloptz.api.EvaluationMetrics;
import io.github.wadiobao.sqloptz.api.SqlGuardListener;
import io.github.wadiobao.sqloptz.api.SqlRule;
import io.github.wadiobao.sqloptz.api.cache.SqlOptzCacheFactory;
import io.github.wadiobao.sqloptz.api.explain.ExplainMetrics;
import io.github.wadiobao.sqloptz.api.pack.RulePack;
import io.github.wadiobao.sqloptz.api.pack.RulePackConfig;
import io.github.wadiobao.sqloptz.api.pack.RulePackLoader;
import io.github.wadiobao.sqloptz.api.parse.ParserConfig;
import io.github.wadiobao.sqloptz.api.parse.SqlParserBackend;
import io.github.wadiobao.sqloptz.api.parse.SqlStatementParser;
import io.github.wadiobao.sqloptz.audit.AuditLogListener;
import io.github.wadiobao.sqloptz.engine.CachingSqlParser;
import io.github.wadiobao.sqloptz.engine.FindingPublisher;
import io.github.wadiobao.sqloptz.engine.ModeResolver;
import io.github.wadiobao.sqloptz.engine.RuleRegistry;
import io.github.wadiobao.sqloptz.engine.RuntimeControl;
import io.github.wadiobao.sqloptz.jdbc.proxy.SmartDataSourceProxy;
import io.github.wadiobao.sqloptz.metrics.MicrometerSqlOptzMetrics;
import io.github.wadiobao.sqloptz.rule.guard.MultiStatementRule;
import io.github.wadiobao.sqloptz.rule.guard.ReadOnlyGuardRule;
import io.github.wadiobao.sqloptz.rule.guard.WriteWithoutWhereRule;
import io.github.wadiobao.sqloptz.rule.lint.FunctionOnIndexedColumnRule;
import io.github.wadiobao.sqloptz.rule.lint.ImplicitTypeCastRule;
import io.github.wadiobao.sqloptz.rule.lint.IndexLeftmostPrefixRule;
import io.github.wadiobao.sqloptz.rule.lint.LargeInListRule;
import io.github.wadiobao.sqloptz.rule.lint.LargeOffsetRule;
import io.github.wadiobao.sqloptz.rule.lint.LeadingWildcardRule;
import io.github.wadiobao.sqloptz.rule.lint.SelectStarRule;
import io.github.wadiobao.sqloptz.rule.lint.UnboundedSelectRule;
import io.github.wadiobao.sqloptz.rule.lint.UnindexedForeignKeyRule;
import io.github.wadiobao.sqloptz.testing.SqlOptzFindingRecorder;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.aspectj.lang.annotation.Aspect;
import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayConfigurationCustomizer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring Boot auto-configuration for {@code sql-optz}.
 *
 * <p>Registers {@link ParserConfig}, {@link SqlStatementParser} (honoring custom
 * {@link SqlParserBackend} and {@link SqlOptzCacheFactory} beans), {@link RuleRegistry}
 * (auto-discovering {@link RulePack} modules via {@link java.util.ServiceLoader} and Spring beans
 * under {@code sql-optz.packs.*}), {@link ModeResolver}, {@link RuntimeControl},
 * {@link FindingPublisher}, {@link SqlOptzDataSourceBeanPostProcessor}, and optional integrations
 * for Micrometer, Spring Boot Actuator ({@code /actuator/sqloptz}), Spring AOP
 * ({@code @SqlOptzBypass}), and Flyway migration DataSource unwrapping.
 *
 * @since 0.1.0
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration",
        "org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration",
        "org.springframework.boot.actuate.autoconfigure.metrics.export.simple.SimpleMetricsExportAutoConfiguration"
})
@ConditionalOnClass(DataSource.class)
@ConditionalOnProperty(prefix = "sql-optz", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(SqlOptzProperties.class)
public class SqlOptzAutoConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(SqlOptzAutoConfiguration.class);

    @Bean
    @ConditionalOnMissingBean
    public ParserConfig sqlOptzParserConfig(SqlOptzProperties properties) {
        return properties.getParser().toParserConfig();
    }

    @Bean
    @ConditionalOnMissingBean
    public SqlStatementParser sqlOptzSqlParser(
            ParserConfig parserConfig,
            ObjectProvider<SqlParserBackend> backendProvider,
            ObjectProvider<SqlOptzCacheFactory> cacheFactoryProvider) {
        SqlParserBackend backend = backendProvider.getIfAvailable(CachingSqlParser::discoverDefaultBackend);
        SqlOptzCacheFactory cacheFactory = cacheFactoryProvider.getIfAvailable(SqlOptzCacheFactory::defaultFactory);
        return new CachingSqlParser(parserConfig, backend, cacheFactory);
    }

    @Bean
    @ConditionalOnMissingBean
    public ModeResolver sqlOptzModeResolver(SqlOptzProperties properties) {
        return new ModeResolver(properties.getDefaultMode(), properties.getRules());
    }

    @Bean
    @ConditionalOnMissingBean
    public RuntimeControl sqlOptzRuntimeControl(SqlOptzProperties properties) {
        return new RuntimeControl(properties.isEnabled(), properties.isDryRun());
    }

    @Bean
    @ConditionalOnMissingBean
    public FindingPublisher sqlOptzFindingPublisher(
            SqlOptzProperties properties,
            ObjectProvider<SqlGuardListener> listenersProvider,
            ObjectProvider<SqlOptzCacheFactory> cacheFactoryProvider) {
        List<SqlGuardListener> listeners = new ArrayList<>(listenersProvider.orderedStream().toList());
        if (properties.getAudit().isEnabled()) {
            listeners.add(new AuditLogListener(properties.getAudit().getMinSeverity()));
        }
        SqlOptzCacheFactory cacheFactory = cacheFactoryProvider.getIfAvailable(SqlOptzCacheFactory::defaultFactory);
        return new FindingPublisher(properties.getMinSeverity(), properties.getLogThrottle(), listeners, cacheFactory);
    }

    record DiscoveredRulePacks(Map<String, RulePack> packs) {
    }

    @Bean
    DiscoveredRulePacks sqlOptzDiscoveredRulePacks(ObjectProvider<RulePack> packBeansProvider) {
        return new DiscoveredRulePacks(discoverPacks(packBeansProvider));
    }

    @Bean
    @ConditionalOnMissingBean
    public RuleRegistry sqlOptzRuleRegistry(
            SqlOptzProperties properties,
            ModeResolver modeResolver,
            ObjectProvider<SqlRule> customRulesProvider,
            DiscoveredRulePacks discoveredRulePacks) {
        Map<String, SqlRule> byId = new LinkedHashMap<>();
        register(byId, new MultiStatementRule(properties.isStrictSemicolon()));
        if (properties.isReadOnly()) {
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
        Set<String> packKnownRuleIds = new HashSet<>();
        for (Map.Entry<String, RulePack> entry : packs.entrySet()) {
            String packId = entry.getKey();
            RulePack pack = entry.getValue();
            for (String knownId : pack.knownRuleIds()) {
                if (knownId != null && !knownId.isBlank()) {
                    packKnownRuleIds.add(knownId.trim().toUpperCase(Locale.ROOT));
                }
            }
            Map<String, Object> rawCfg = effectivePackConfigs.get(packId);
            RulePackConfig cfg = rawCfg == null ? RulePackConfig.EMPTY : new RulePackConfig(rawCfg);
            List<SqlRule> packRules = pack.createRules(cfg);
            if (packRules != null && !packRules.isEmpty()) {
                for (SqlRule rule : packRules) {
                    register(byId, rule);
                    if (rule.category() == io.github.wadiobao.sqloptz.api.RuleCategory.GUARD
                            && modeResolver.modeOf(rule) != io.github.wadiobao.sqloptz.api.Mode.ENFORCE) {
                        LOG.warn("security pack rule '{}' is registered in {} mode (non-blocking) — "
                                + "set sql-optz.rules.{}=ENFORCE when ready to block",
                                rule.id(), modeResolver.modeOf(rule), rule.id());
                    }
                }
                LOG.info("registered {} rule(s) from sql-optz pack '{}' ({})",
                        packRules.size(), packId, pack.displayName());
            }
        }

        // Warn when YAML configures a pack that is not on the classpath.
        for (String configuredPackId : effectivePackConfigs.keySet()) {
            if (!packs.containsKey(configuredPackId)) {
                LOG.warn("sql-optz.packs.{} is configured, but no RulePack with id '{}' was found on the classpath "
                        + "(add io.github.wadiobao:sql-optz-pack-{})",
                        configuredPackId, configuredPackId, configuredPackId);
            }
        }

        // User-provided SqlRule beans are added last (and override built-ins/pack rules with the same ID).
        customRulesProvider.orderedStream().forEach(rule -> byId.put(rule.id(), rule));

        // Warn on any unknown rule IDs in sql-optz.rules so typos never silently fail open.
        for (String configuredId : properties.getRules().keySet()) {
            String normalized = configuredId == null ? "" : configuredId.trim().toUpperCase(Locale.ROOT);
            if (!normalized.isEmpty()
                    && !byId.containsKey(normalized)
                    && !packKnownRuleIds.contains(normalized)
                    && !SqlOptzActuatorEndpoint.LIFECYCLE_RULE_IDS.contains(normalized)) {
                LOG.warn("sql-optz.rules contains unknown ruleId '{}' — check for typos to avoid silent fail-open",
                        normalized);
            }
        }
        return new RuleRegistry(new ArrayList<>(byId.values()));
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "sql-optz.testing", name = "record-findings", havingValue = "true")
    public SqlOptzFindingRecorder sqlOptzFindingRecorder() {
        LOG.warn("sql-optz.testing.record-findings=true is enabled; use only in automated test environments");
        return new SqlOptzFindingRecorder();
    }

    @Bean
    public static SqlOptzDataSourceBeanPostProcessor sqlOptzDataSourceBeanPostProcessor(
            ObjectProvider<SqlOptzProperties> propertiesProvider,
            ObjectProvider<SqlStatementParser> parserProvider,
            ObjectProvider<RuleRegistry> registryProvider,
            ObjectProvider<ModeResolver> modeResolverProvider,
            ObjectProvider<RuntimeControl> runtimeControlProvider,
            ObjectProvider<FindingPublisher> publisherProvider,
            ObjectProvider<ExplainMetrics> explainMetricsProvider,
            ObjectProvider<EvaluationMetrics> evaluationMetricsProvider,
            ObjectProvider<SqlOptzCacheFactory> cacheFactoryProvider) {
        return new SqlOptzDataSourceBeanPostProcessor(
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
            "io.github.wadiobao.sqloptz.metrics.MicrometerSqlOptzMetrics"
    })
    static class MicrometerConfiguration {

        @Bean
        @ConditionalOnBean(MeterRegistry.class)
        @ConditionalOnMissingBean
        MicrometerSqlOptzMetrics sqlOptzMicrometerMetrics(MeterRegistry registry, SqlStatementParser parser) {
            MicrometerSqlOptzMetrics metrics = new MicrometerSqlOptzMetrics(registry);
            metrics.bindParserCache(parser);
            return metrics;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.actuate.endpoint.annotation.Endpoint")
    static class ActuatorConfiguration {

        @Bean
        @ConditionalOnMissingBean
        SqlOptzActuatorEndpoint sqlOptzActuatorEndpoint(
                RuntimeControl runtimeControl,
                RuleRegistry registry,
                ModeResolver modeResolver,
                SqlStatementParser parser,
                ObjectProvider<FindingPublisher> publisherProvider,
                DiscoveredRulePacks discoveredRulePacks) {
            Set<String> packRuleIds = new HashSet<>();
            for (RulePack pack : discoveredRulePacks.packs().values()) {
                packRuleIds.addAll(pack.knownRuleIds());
            }
            return new SqlOptzActuatorEndpoint(
                    runtimeControl, registry, modeResolver, parser,
                    publisherProvider.getIfAvailable(), packRuleIds);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(Aspect.class)
    static class AopBypassConfiguration {

        @Bean
        @ConditionalOnMissingBean
        SqlOptzBypassAspect sqlOptzBypassAspect() {
            return new SqlOptzBypassAspect();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({Flyway.class, FlywayConfigurationCustomizer.class})
    static class FlywayMigrationConfiguration {

        @Bean
        FlywayConfigurationCustomizer sqlOptzFlywayDataSourceUnwrapper(SqlOptzProperties properties) {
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

    private static Map<String, Map<String, Object>> resolvePackConfigs(SqlOptzProperties properties) {
        Map<String, Map<String, Object>> merged = new LinkedHashMap<>();
        if (properties.getPacks() != null) {
            for (Map.Entry<String, Map<String, Object>> entry : properties.getPacks().entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    merged.put(entry.getKey().trim().toLowerCase(Locale.ROOT), new LinkedHashMap<>(entry.getValue()));
                }
            }
        }
        // Backward-compatible bridge from legacy sql-optz.fintech.* to sql-optz.packs.fintech.*
        SqlOptzProperties.Fintech legacyFintech = properties.getFintech();
        boolean hasLegacyFintech = legacyFintech != null
                && (!legacyFintech.getLedgerTables().isEmpty()
                        || legacyFintech.isPiiEnabled()
                        || !legacyFintech.getPiiColumns().isEmpty()
                        || legacyFintech.isPiiBlocking());
        if (hasLegacyFintech) {
            LOG.warn("sql-optz.fintech.* is deprecated; migrate to sql-optz.packs.fintech.*");
            Map<String, Object> fintechMap = merged.computeIfAbsent("fintech", k -> new LinkedHashMap<>());
            if (!legacyFintech.getLedgerTables().isEmpty()) {
                fintechMap.putIfAbsent("ledger-tables", legacyFintech.getLedgerTables());
            }
            if (legacyFintech.isPiiEnabled()) {
                fintechMap.putIfAbsent("pii-enabled", Boolean.TRUE);
            }
            if (!legacyFintech.getPiiColumns().isEmpty()) {
                fintechMap.putIfAbsent("pii-columns", legacyFintech.getPiiColumns());
            }
            if (legacyFintech.isPiiBlocking()) {
                fintechMap.putIfAbsent("pii-blocking", Boolean.TRUE);
            }
        }
        return merged;
    }

    private static void register(Map<String, SqlRule> byId, SqlRule rule) {
        byId.put(rule.id(), rule);
    }
}
