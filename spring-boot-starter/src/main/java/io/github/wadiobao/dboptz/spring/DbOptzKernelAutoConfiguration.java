package io.github.wadiobao.dboptz.spring;

import io.github.wadiobao.dboptz.kernel.api.GuardListener;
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
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * {@link OptzFindingRecorder}, {@link MicrometerOptzMetrics}, and {@link DbOptzBypassAspect}).
 *
 * <p>Activates regardless of whether relational JDBC, MongoDB, or Redis is on the classpath so
 * polyglot applications share a single kill-switch, SIEM audit pipeline, and Micrometer adapter.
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
