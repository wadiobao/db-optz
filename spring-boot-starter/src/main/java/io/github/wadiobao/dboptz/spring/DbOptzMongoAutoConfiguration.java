package io.github.wadiobao.dboptz.spring;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoExplainConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.engine.MongoOperationTracker;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleEngine;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleRegistry;
import io.github.wadiobao.dboptz.mongo.explain.MongoAsyncExplainAnalyzer;
import io.github.wadiobao.dboptz.mongo.proxy.SmartMongoClientProxy;
import io.github.wadiobao.dboptz.mongo.rule.MongoAiSandboxRule;
import io.github.wadiobao.dboptz.mongo.rule.MongoReadOnlyGuardRule;
import io.github.wadiobao.dboptz.mongo.rule.MongoTenantInsertRequiredRule;
import io.github.wadiobao.dboptz.mongo.rule.MongoTenantIsolationRule;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.util.ClassUtils;

/**
 * MongoDB NoSQL auto-configuration for {@code db-optz-mongo}.
 *
 * <p>Activates strictly when BOTH {@code com.mongodb.client.MongoClient} and
 * {@code io.github.wadiobao.dboptz.mongo.proxy.SmartMongoClientProxy} are present on the
 * classpath, wiring {@link MongoRuleRegistry} (contributing Mongo rules to shared validation and
 * {@code /actuator/dboptz}), {@link MongoAsyncExplainAnalyzer}, {@link MongoOperationTracker},
 * {@link MongoRuleEngine}, and an idempotent {@link BeanPostProcessor} wrapping {@link MongoClient}
 * (plus Spring Data {@link MongoDatabaseFactory} when present).
 *
 * @since 0.5.0
 */
@AutoConfiguration(after = DbOptzKernelAutoConfiguration.class)
@ConditionalOnClass(name = {
        "com.mongodb.client.MongoClient",
        "io.github.wadiobao.dboptz.mongo.proxy.SmartMongoClientProxy"
})
@Conditional(DbOptzMongoAutoConfiguration.MongoEnabledCondition.class)
public class DbOptzMongoAutoConfiguration {

    static final class MongoEnabledCondition extends AllNestedConditions {

        MongoEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @ConditionalOnProperty(prefix = "db-optz", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class MasterEnabled {
        }

        @ConditionalOnProperty(prefix = "db-optz.mongo", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class MongoAdapterEnabled {
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(DbOptzMongoAutoConfiguration.class);

    @Bean
    @ConditionalOnMissingBean
    public MongoConfig dbOptzMongoConfig(DbOptzProperties properties) {
        DbOptzProperties.MongoOptions m = properties.getMongo();
        DbOptzProperties.MongoTenant t = m.getTenant();
        DbOptzProperties.MongoAiSandbox ai = m.getAiSandbox();
        DbOptzProperties.MongoExplain ex = m.getExplain();

        MongoConfig.TenantConfig tenantCfg = new MongoConfig.TenantConfig(
                t.isEnabled(),
                t.getTenantField(),
                t.getTenantCollections(),
                t.getExemptCollections(),
                t.isEnforceAllCollections(),
                t.isForbidTenantFieldUpdate(),
                t.isAllowMultiTenantIn(),
                t.isVerifyTenantContext(),
                t.isRequireTenantContext(),
                t.isRequireInsertField());

        MongoConfig.AiSandboxConfig aiCfg = new MongoConfig.AiSandboxConfig(
                ai.isEnabled(),
                ai.getAllowedCollections(),
                ai.getDeniedCollections(),
                ai.getDeniedFields(),
                ai.getMaxRows(),
                ai.getMaxSkip(),
                ai.getMaxPipelineStages(),
                ai.getMaxLookupStages());

        MongoExplainConfig explainCfg = new MongoExplainConfig(
                ex.isEnabled(),
                ex.getSampleRate(),
                ex.getMaxPerMinute(),
                ex.getMaxConcurrent(),
                ex.getQueueCapacity(),
                ex.getMaxTime(),
                ex.getDedupeTtl(),
                ex.getDedupeMaxEntries());

        return new MongoConfig(
                m.getMaxBsonDepth(),
                m.getMaxBsonNodes(),
                m.isReadOnly() || properties.isReadOnly(),
                m.getLargeSkip(),
                m.getNPlusOneThreshold(),
                tenantCfg,
                aiCfg,
                explainCfg);
    }

    @Bean
    @ConditionalOnMissingBean
    public MongoRuleRegistry dbOptzMongoRuleRegistry(
            DbOptzProperties properties,
            MongoConfig mongoConfig,
            ModeResolver modeResolver,
            ObjectProvider<MongoRule> customMongoRulesProvider) {
        boolean forceReadOnly = isMongoReadOnlyConfigured(properties, modeResolver);
        List<MongoRule> custom = customMongoRulesProvider.orderedStream().toList();
        MongoRuleRegistry registry = MongoRuleRegistry.fromConfig(mongoConfig, forceReadOnly, custom);

        // Fail fast if a user explicitly sets ENFORCE on an optional Mongo security guard that is disabled.
        if (properties.getRules() != null) {
            for (Map.Entry<String, Mode> entry : properties.getRules().entrySet()) {
                if (entry.getKey() == null || entry.getValue() != Mode.ENFORCE) {
                    continue;
                }
                String norm = entry.getKey().trim().toUpperCase(Locale.ROOT);
                if ((MongoTenantIsolationRule.RULE_ID.equals(norm) || MongoTenantInsertRequiredRule.RULE_ID.equals(norm))
                        && !mongoConfig.tenant().enabled()) {
                    throw new IllegalStateException(
                            "db-optz.rules." + norm + "=ENFORCE requires db-optz.mongo.tenant.enabled=true "
                                    + "(preventing silent fail-open)");
                }
                if (MongoAiSandboxRule.RULE_ID.equals(norm) && !mongoConfig.aiSandbox().enabled()) {
                    throw new IllegalStateException(
                            "db-optz.rules." + norm + "=ENFORCE requires db-optz.mongo.ai-sandbox.enabled=true "
                                    + "(preventing silent fail-open)");
                }
            }
        }
        for (MongoRule rule : registry.mongoRules()) {
            if (rule.category() == RuleCategory.GUARD && modeResolver.modeOf(rule) != Mode.ENFORCE) {
                LOG.warn("MongoDB security guard '{}' is registered in {} mode (non-blocking) — "
                        + "set db-optz.rules.{}=ENFORCE when ready to block",
                        rule.id(), modeResolver.modeOf(rule), rule.id());
            }
        }
        return registry;
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public MongoAsyncExplainAnalyzer dbOptzMongoAsyncExplainAnalyzer(
            MongoConfig mongoConfig,
            FindingPublisher publisher,
            ObjectProvider<ExplainMetrics> explainMetricsProvider,
            ObjectProvider<OptzCacheFactory> cacheFactoryProvider) {
        return new MongoAsyncExplainAnalyzer(
                publisher,
                mongoConfig.explain(),
                explainMetricsProvider.getIfAvailable(() -> ExplainMetrics.NOOP),
                cacheFactoryProvider.getIfAvailable(OptzCacheFactory::defaultFactory));
    }

    @Bean
    @ConditionalOnMissingBean
    public MongoOperationTracker dbOptzMongoOperationTracker(
            MongoConfig mongoConfig,
            ModeResolver modeResolver,
            RuntimeControl runtimeControl,
            FindingPublisher publisher) {
        return new MongoOperationTracker(
                mongoConfig.nPlusOneThreshold(), modeResolver, runtimeControl, publisher);
    }

    @Bean
    @ConditionalOnMissingBean
    public MongoRuleEngine dbOptzMongoRuleEngine(
            MongoConfig mongoConfig,
            MongoRuleRegistry registry,
            ModeResolver modeResolver,
            RuntimeControl runtimeControl,
            FindingPublisher publisher,
            ObjectProvider<EvaluationMetrics> metricsProvider,
            MongoOperationTracker tracker,
            MongoAsyncExplainAnalyzer explainAnalyzer) {
        return new MongoRuleEngine(
                mongoConfig,
                registry,
                modeResolver,
                runtimeControl,
                publisher,
                metricsProvider.getIfAvailable(() -> EvaluationMetrics.NOOP),
                tracker,
                explainAnalyzer);
    }

    @Bean
    public static DbOptzMongoBeanPostProcessor dbOptzMongoBeanPostProcessor(
            ObjectProvider<MongoRuleEngine> engineProvider) {
        return new DbOptzMongoBeanPostProcessor(engineProvider);
    }

    /**
     * Isolated helper referencing {@link MongoDatabaseFactory} only when Spring Data MongoDB is on
     * the classpath (loaded lazily by the JVM only after {@link ClassUtils#isPresent} returns true).
     */
    private static final class SpringDataMongoFactorySupport {

        private interface WrappedMongoDatabaseFactoryMarker {
        }

        private SpringDataMongoFactorySupport() {
        }

        static boolean isMongoDatabaseFactory(Object bean) {
            return bean instanceof MongoDatabaseFactory;
        }

        static Object wrapIfApplicable(Object bean, MongoRuleEngine engine) {
            if (!(bean instanceof MongoDatabaseFactory factory)) {
                return bean;
            }
            if (Proxy.isProxyClass(bean.getClass()) && bean instanceof WrappedMongoDatabaseFactoryMarker) {
                return bean;
            }
            return wrapDatabaseFactory(factory, engine);
        }

        private static MongoDatabaseFactory wrapDatabaseFactory(
                MongoDatabaseFactory delegate, MongoRuleEngine engine) {
            List<Class<?>> interfaces = new ArrayList<>();
            interfaces.add(MongoDatabaseFactory.class);
            interfaces.add(WrappedMongoDatabaseFactoryMarker.class);
            if (delegate instanceof DisposableBean) {
                interfaces.add(DisposableBean.class);
            }
            return (MongoDatabaseFactory) Proxy.newProxyInstance(
                    MongoDatabaseFactory.class.getClassLoader(),
                    interfaces.toArray(Class<?>[]::new),
                    (proxy, method, args) -> {
                        try {
                            Object result = method.invoke(delegate, args);
                            if ("getMongoDatabase".equals(method.getName()) && result instanceof MongoDatabase db) {
                                // Idempotent: skips wrapping if MongoClient was already proxied.
                                return SmartMongoClientProxy.wrap(db, engine);
                            }
                            if ("withSession".equals(method.getName())
                                    && result instanceof MongoDatabaseFactory sessionFactory
                                    && !(sessionFactory instanceof WrappedMongoDatabaseFactoryMarker)) {
                                return wrapDatabaseFactory(sessionFactory, engine);
                            }
                            return result;
                        } catch (InvocationTargetException e) {
                            throw e.getTargetException();
                        }
                    });
        }
    }

    /**
     * Static {@link BeanPostProcessor} wrapping {@link MongoClient} (and optionally Spring Data
     * {@code MongoDatabaseFactory}) idempotently with {@link SmartMongoClientProxy}.
     */
    public static final class DbOptzMongoBeanPostProcessor implements BeanPostProcessor {

        private static final boolean SPRING_DATA_MONGO_PRESENT = ClassUtils.isPresent(
                "org.springframework.data.mongodb.MongoDatabaseFactory",
                DbOptzMongoBeanPostProcessor.class.getClassLoader());

        private final ObjectProvider<MongoRuleEngine> engineProvider;

        DbOptzMongoBeanPostProcessor(ObjectProvider<MongoRuleEngine> engineProvider) {
            this.engineProvider = Objects.requireNonNull(engineProvider, "engineProvider");
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
            if (bean instanceof MongoClient client) {
                if (SmartMongoClientProxy.isWrapped(client)) {
                    return bean;
                }
                MongoRuleEngine engine = engineProvider.getIfAvailable();
                if (engine == null) {
                    return bean;
                }
                LOG.info("wrapping MongoClient bean '{}' with db-optz-mongo guard proxy", beanName);
                return SmartMongoClientProxy.wrap(client, engine);
            }
            if (SPRING_DATA_MONGO_PRESENT && SpringDataMongoFactorySupport.isMongoDatabaseFactory(bean)) {
                MongoRuleEngine engine = engineProvider.getIfAvailable();
                if (engine != null) {
                    Object wrapped = SpringDataMongoFactorySupport.wrapIfApplicable(bean, engine);
                    if (wrapped != bean) {
                        LOG.info("wrapping MongoDatabaseFactory bean '{}' with db-optz-mongo guard proxy", beanName);
                    }
                    return wrapped;
                }
            }
            return bean;
        }
    }

    private static boolean isMongoReadOnlyConfigured(DbOptzProperties properties, ModeResolver modeResolver) {
        Mode fromResolver = modeResolver.configuredOverrides().get(MongoReadOnlyGuardRule.RULE_ID);
        if (fromResolver != null && fromResolver != Mode.OFF) {
            return true;
        }
        if (properties.getRules() != null) {
            for (Map.Entry<String, Mode> entry : properties.getRules().entrySet()) {
                if (entry.getKey() != null
                        && MongoReadOnlyGuardRule.RULE_ID.equalsIgnoreCase(entry.getKey().trim())
                        && entry.getValue() != null
                        && entry.getValue() != Mode.OFF) {
                    return true;
                }
            }
        }
        return false;
    }
}
