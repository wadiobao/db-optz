package io.github.wadiobao.sqloptz.spring;

import io.github.wadiobao.sqloptz.api.EvaluationMetrics;
import io.github.wadiobao.sqloptz.api.SqlGuardListener;
import io.github.wadiobao.sqloptz.api.SqlRule;
import io.github.wadiobao.sqloptz.api.explain.ExplainMetrics;
import io.github.wadiobao.sqloptz.audit.AuditLogListener;
import io.github.wadiobao.sqloptz.engine.FindingPublisher;
import io.github.wadiobao.sqloptz.engine.ModeResolver;
import io.github.wadiobao.sqloptz.engine.RuleRegistry;
import io.github.wadiobao.sqloptz.engine.RuntimeControl;
import io.github.wadiobao.sqloptz.internal.parse.ParserConfig;
import io.github.wadiobao.sqloptz.internal.parse.SqlParser;
import io.github.wadiobao.sqloptz.jdbc.proxy.SmartDataSourceProxy;
import io.github.wadiobao.sqloptz.metrics.MicrometerSqlOptzMetrics;
import io.github.wadiobao.sqloptz.rule.fintech.LedgerAppendOnlyRule;
import io.github.wadiobao.sqloptz.rule.fintech.PiiColumnAccessRule;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * <p>Registers {@link ParserConfig}, {@link SqlParser}, {@link RuleRegistry}, {@link ModeResolver},
 * {@link RuntimeControl}, {@link FindingPublisher}, {@link SqlOptzDataSourceBeanPostProcessor},
 * and optional integrations for Micrometer, Spring Boot Actuator ({@code /actuator/sqloptz}),
 * Spring AOP ({@code @SqlOptzBypass}), and Flyway migration DataSource unwrapping.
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
    public SqlParser sqlOptzSqlParser(ParserConfig parserConfig) {
        return new SqlParser(parserConfig);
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
            ObjectProvider<SqlGuardListener> listenersProvider) {
        List<SqlGuardListener> listeners = new ArrayList<>(listenersProvider.orderedStream().toList());
        if (properties.getAudit().isEnabled()) {
            listeners.add(new AuditLogListener(properties.getAudit().getMinSeverity()));
        }
        return new FindingPublisher(properties.getMinSeverity(), properties.getLogThrottle(), listeners);
    }

    @Bean
    @ConditionalOnMissingBean
    public RuleRegistry sqlOptzRuleRegistry(
            SqlOptzProperties properties,
            ObjectProvider<SqlRule> customRulesProvider) {
        Map<String, SqlRule> byId = new LinkedHashMap<>();
        register(byId, new MultiStatementRule(properties.isStrictSemicolon()));
        if (properties.isReadOnly()) {
            register(byId, new ReadOnlyGuardRule());
        }
        register(byId, new WriteWithoutWhereRule());
        if (!properties.getFintech().getLedgerTables().isEmpty()) {
            register(byId, new LedgerAppendOnlyRule(properties.getFintech().getLedgerTables()));
        }
        register(byId, new SelectStarRule());
        register(byId, new LeadingWildcardRule());
        register(byId, new LargeOffsetRule(properties.getLint().getLargeOffset()));
        register(byId, new FunctionOnIndexedColumnRule());
        register(byId, new ImplicitTypeCastRule());
        register(byId, new IndexLeftmostPrefixRule());
        register(byId, new UnboundedSelectRule(properties.getLint().getUnboundedSelectRows()));
        register(byId, new UnindexedForeignKeyRule());
        register(byId, new LargeInListRule(properties.getLint().getLargeInList()));
        if (properties.getFintech().isPiiEnabled()) {
            List<String> piiCols = properties.getFintech().getPiiColumns();
            var patterns = piiCols.isEmpty() ? PiiColumnAccessRule.DEFAULT_PII_PATTERNS : piiCols;
            register(byId, properties.getFintech().isPiiBlocking()
                    ? PiiColumnAccessRule.strict(patterns)
                    : PiiColumnAccessRule.advisory(patterns));
        }

        // User-provided SqlRule beans are added (and override built-ins with the same ID).
        customRulesProvider.orderedStream().forEach(rule -> byId.put(rule.id(), rule));

        // Warn on any unknown rule IDs in sql-optz.rules so typos never silently fail open.
        for (String configuredId : properties.getRules().keySet()) {
            String normalized = configuredId == null ? "" : configuredId.trim().toUpperCase(java.util.Locale.ROOT);
            if (!normalized.isEmpty()
                    && !byId.containsKey(normalized)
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
            ObjectProvider<SqlParser> parserProvider,
            ObjectProvider<RuleRegistry> registryProvider,
            ObjectProvider<ModeResolver> modeResolverProvider,
            ObjectProvider<RuntimeControl> runtimeControlProvider,
            ObjectProvider<FindingPublisher> publisherProvider,
            ObjectProvider<ExplainMetrics> explainMetricsProvider,
            ObjectProvider<EvaluationMetrics> evaluationMetricsProvider) {
        return new SqlOptzDataSourceBeanPostProcessor(
                propertiesProvider,
                parserProvider,
                registryProvider,
                modeResolverProvider,
                runtimeControlProvider,
                publisherProvider,
                explainMetricsProvider,
                evaluationMetricsProvider);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(MeterRegistry.class)
    static class MicrometerConfiguration {

        @Bean
        @ConditionalOnBean(MeterRegistry.class)
        @ConditionalOnMissingBean
        MicrometerSqlOptzMetrics sqlOptzMicrometerMetrics(MeterRegistry registry, SqlParser parser) {
            MicrometerSqlOptzMetrics metrics = new MicrometerSqlOptzMetrics(registry);
            metrics.bindParserCache(parser);
            return metrics;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(Endpoint.class)
    static class ActuatorConfiguration {

        @Bean
        @ConditionalOnMissingBean
        SqlOptzActuatorEndpoint sqlOptzActuatorEndpoint(
                RuntimeControl runtimeControl,
                RuleRegistry registry,
                ModeResolver modeResolver,
                SqlParser parser,
                ObjectProvider<FindingPublisher> publisherProvider) {
            return new SqlOptzActuatorEndpoint(
                    runtimeControl, registry, modeResolver, parser, publisherProvider.getIfAvailable());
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

    private static void register(Map<String, SqlRule> byId, SqlRule rule) {
        byId.put(rule.id(), rule);
    }
}
