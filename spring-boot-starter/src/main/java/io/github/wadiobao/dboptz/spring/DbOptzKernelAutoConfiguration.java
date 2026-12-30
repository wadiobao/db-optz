package io.github.wadiobao.dboptz.spring;

import io.github.wadiobao.dboptz.kernel.api.GuardListener;
import io.github.wadiobao.dboptz.kernel.api.OptzRule;
import io.github.wadiobao.dboptz.kernel.api.OptzRuleContributor;
import io.github.wadiobao.dboptz.kernel.api.cache.CacheStatsProvider;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory;
import io.github.wadiobao.dboptz.kernel.audit.AuditLogListener;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder;
import io.github.wadiobao.dboptz.metrics.MicrometerOptzMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Engine-agnostic Spring Boot auto-configuration for the {@code db-optz-kernel} governance layer
 * ({@link ModeResolver}, {@link RuntimeControl}, {@link FindingPublisher},
 * {@link OptzFindingRecorder}, {@link MicrometerOptzMetrics}, {@link DbOptzActuatorEndpoint},
 * and {@link DbOptzBypassAspect}).
 *
 * <p>Uses strictly {@code db-optz-kernel} types so SQL-only, MongoDB-only, and polyglot services
 * share a single kill-switch, SIEM audit pipeline, and Micrometer adapter with zero cross-engine
 * classpath coupling.
 *
 * @since 0.5.0
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration",
        "org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration",
        "org.springframework.boot.actuate.autoconfigure.metrics.export.simple.SimpleMetricsExportAutoConfiguration"
})
@ConditionalOnProperty(prefix = "db-optz", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(DbOptzProperties.class)
public class DbOptzKernelAutoConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(DbOptzKernelAutoConfiguration.class);

    @Bean
    @ConditionalOnMissingBean
    public ModeResolver dbOptzModeResolver(DbOptzProperties properties) {
        return new ModeResolver(properties.getDefaultMode(), properties.getRules());
    }

    @Bean
    @ConditionalOnMissingBean
    public RuntimeControl dbOptzRuntimeControl(DbOptzProperties properties) {
        return new RuntimeControl(properties.isEnabled(), properties.isDryRun());
    }

    @Bean
    @ConditionalOnMissingBean
    public FindingPublisher dbOptzFindingPublisher(
            DbOptzProperties properties,
            ObjectProvider<GuardListener> listenersProvider,
            ObjectProvider<OptzCacheFactory> cacheFactoryProvider) {
        List<GuardListener> listeners = new ArrayList<>(listenersProvider.orderedStream().toList());
        if (properties.getAudit().isEnabled()) {
            listeners.add(new AuditLogListener(properties.getAudit().getMinSeverity()));
        }
        OptzCacheFactory cacheFactory = cacheFactoryProvider.getIfAvailable(OptzCacheFactory::defaultFactory);
        return new FindingPublisher(properties.getMinSeverity(), properties.getLogThrottle(), listeners, cacheFactory);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "db-optz.testing", name = "record-findings", havingValue = "true")
    public OptzFindingRecorder dbOptzFindingRecorder() {
        LOG.warn("db-optz.testing.record-findings=true is enabled; use only in automated test environments");
        return new OptzFindingRecorder();
    }

    /**
     * Validates all {@code db-optz.rules.*} overrides against the union of all registered
     * {@link OptzRuleContributor} plugins (SQL, MongoDB, etc.) to fail fast on typos without
     * introducing circular dependencies, and logs a clear warning if zero database plugins are
     * installed on the classpath.
     */
    @Bean
    InitializingBean dbOptzValidateConfiguredRules(
            DbOptzProperties properties,
            ObjectProvider<OptzRuleContributor> contributorsProvider) {
        return () -> {
            List<OptzRuleContributor> contributors = contributorsProvider.orderedStream().toList();
            if (contributors.isEmpty()) {
                LOG.warn("db-optz-spring-boot-starter is active, but no database plugin was detected on the "
                        + "classpath. Add io.github.wadiobao:db-optz-dialect-postgres (PostgreSQL/SQL) and/or "
                        + "io.github.wadiobao:db-optz-mongo (MongoDB) to enable query governance.");
            }
            if (properties.getRules() == null || properties.getRules().isEmpty()) {
                return;
            }
            Set<String> knownRuleIds = new TreeSet<>(DbOptzActuatorEndpoint.LIFECYCLE_RULE_IDS);
            for (OptzRuleContributor contributor : contributors) {
                if (contributor == null) {
                    continue;
                }
                for (OptzRule rule : contributor.rules()) {
                    knownRuleIds.add(rule.id().toUpperCase(Locale.ROOT));
                }
                for (String id : contributor.knownRuleIds()) {
                    if (id != null && !id.isBlank()) {
                        knownRuleIds.add(id.trim().toUpperCase(Locale.ROOT));
                    }
                }
            }
            Set<String> unknownRuleIds = new TreeSet<>();
            for (String configuredId : properties.getRules().keySet()) {
                String normalized = configuredId == null ? "" : configuredId.trim().toUpperCase(Locale.ROOT);
                if (normalized.isEmpty() || !knownRuleIds.contains(normalized)) {
                    unknownRuleIds.add(normalized.isEmpty() ? "<blank>" : normalized);
                }
            }
            if (!unknownRuleIds.isEmpty()) {
                throw new IllegalArgumentException(
                        "Unknown ruleId(s) in db-optz.rules: " + unknownRuleIds
                                + ". Check for typos or missing database/pack plugins to avoid silent fail-open. "
                                + "Known rules: " + knownRuleIds);
            }
        };
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.actuate.endpoint.annotation.Endpoint")
    static class ActuatorConfiguration {

        @Bean
        @ConditionalOnMissingBean
        DbOptzActuatorEndpoint dbOptzActuatorEndpoint(
                DbOptzProperties properties,
                RuntimeControl runtimeControl,
                ModeResolver modeResolver,
                ObjectProvider<OptzRuleContributor> contributorsProvider,
                ObjectProvider<CacheStatsProvider> parserCacheStatsProvider,
                ObjectProvider<FindingPublisher> publisherProvider) {
            return new DbOptzActuatorEndpoint(
                    runtimeControl,
                    contributorsProvider.orderedStream().toList(),
                    modeResolver,
                    parserCacheStatsProvider.orderedStream().findFirst().orElse(null),
                    publisherProvider.getIfAvailable(),
                    properties.getActuator().isAllowWrite());
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = {
            "io.micrometer.core.instrument.MeterRegistry",
            "io.github.wadiobao.dboptz.metrics.MicrometerOptzMetrics"
    })
    static class MicrometerConfiguration {

        @Bean
        @ConditionalOnBean(MeterRegistry.class)
        @ConditionalOnMissingBean
        MicrometerOptzMetrics dbOptzMicrometerMetrics(MeterRegistry registry) {
            return new MicrometerOptzMetrics(registry);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(Aspect.class)
    static class AopBypassConfiguration {

        @Bean
        @ConditionalOnMissingBean
        DbOptzBypassAspect dbOptzBypassAspect() {
            return new DbOptzBypassAspect();
        }
    }
}
