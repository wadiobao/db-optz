package io.github.wadiobao.sqloptz.spring;

import io.github.wadiobao.sqloptz.api.EvaluationMetrics;
import io.github.wadiobao.sqloptz.api.cache.SqlOptzCacheFactory;
import io.github.wadiobao.sqloptz.api.explain.ExplainConfig;
import io.github.wadiobao.sqloptz.api.explain.ExplainMetrics;
import io.github.wadiobao.sqloptz.api.metadata.SchemaMetadata;
import io.github.wadiobao.sqloptz.api.parse.SqlStatementParser;
import io.github.wadiobao.sqloptz.engine.FindingPublisher;
import io.github.wadiobao.sqloptz.engine.ModeResolver;
import io.github.wadiobao.sqloptz.engine.RuleEngine;
import io.github.wadiobao.sqloptz.engine.RuleRegistry;
import io.github.wadiobao.sqloptz.engine.RuntimeControl;
import io.github.wadiobao.sqloptz.jdbc.explain.AsyncExplainAnalyzer;
import io.github.wadiobao.sqloptz.jdbc.metadata.JdbcMetadataExtractor;
import io.github.wadiobao.sqloptz.jdbc.proxy.SmartDataSourceProxy;
import java.lang.reflect.Method;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;

/**
 * Wraps Spring-managed {@link DataSource} beans with {@link SmartDataSourceProxy}, skipping
 * explicitly excluded or migration-dedicated DataSources ({@code @FlywayDataSource},
 * {@code @LiquibaseDataSource}), automatically unwrapping {@link SmartDataSourceProxy} on
 * {@code SpringLiquibase} beans before migration execution, and running bulk
 * {@code @sqloptz:*} schema tag warm-up via {@link SmartInitializingSingleton} after migrations
 * have completed.
 *
 * @since 0.1.0
 */
public final class SqlOptzDataSourceBeanPostProcessor
        implements BeanPostProcessor, DisposableBean, BeanFactoryAware, SmartInitializingSingleton {

    private static final Logger LOG = LoggerFactory.getLogger(SqlOptzDataSourceBeanPostProcessor.class);
    private static final String FLYWAY_DS_ANNOTATION =
            "org.springframework.boot.autoconfigure.flyway.FlywayDataSource";
    private static final String LIQUIBASE_DS_ANNOTATION =
            "org.springframework.boot.autoconfigure.liquibase.LiquibaseDataSource";
    private static final String SPRING_LIQUIBASE_CLASS =
            "liquibase.integration.spring.SpringLiquibase";

    private final ObjectProvider<SqlOptzProperties> propertiesProvider;
    private final ObjectProvider<SqlStatementParser> parserProvider;
    private final ObjectProvider<RuleRegistry> registryProvider;
    private final ObjectProvider<ModeResolver> modeResolverProvider;
    private final ObjectProvider<RuntimeControl> runtimeControlProvider;
    private final ObjectProvider<FindingPublisher> publisherProvider;
    private final ObjectProvider<ExplainMetrics> explainMetricsProvider;
    private final ObjectProvider<EvaluationMetrics> evaluationMetricsProvider;
    private final ObjectProvider<SqlOptzCacheFactory> cacheFactoryProvider;
    private final Map<String, AsyncExplainAnalyzer> explainAnalyzersByBean = new ConcurrentHashMap<>();
    private final Map<String, JdbcMetadataExtractor> metadataExtractorsByBean = new ConcurrentHashMap<>();
    private volatile ConfigurableListableBeanFactory beanFactory;

    public SqlOptzDataSourceBeanPostProcessor(
            ObjectProvider<SqlOptzProperties> propertiesProvider,
            ObjectProvider<SqlStatementParser> parserProvider,
            ObjectProvider<RuleRegistry> registryProvider,
            ObjectProvider<ModeResolver> modeResolverProvider,
            ObjectProvider<RuntimeControl> runtimeControlProvider,
            ObjectProvider<FindingPublisher> publisherProvider,
            ObjectProvider<ExplainMetrics> explainMetricsProvider,
            ObjectProvider<EvaluationMetrics> evaluationMetricsProvider) {
        this(propertiesProvider, parserProvider, registryProvider, modeResolverProvider,
                runtimeControlProvider, publisherProvider, explainMetricsProvider,
                evaluationMetricsProvider, null);
    }

    public SqlOptzDataSourceBeanPostProcessor(
            ObjectProvider<SqlOptzProperties> propertiesProvider,
            ObjectProvider<SqlStatementParser> parserProvider,
            ObjectProvider<RuleRegistry> registryProvider,
            ObjectProvider<ModeResolver> modeResolverProvider,
            ObjectProvider<RuntimeControl> runtimeControlProvider,
            ObjectProvider<FindingPublisher> publisherProvider,
            ObjectProvider<ExplainMetrics> explainMetricsProvider,
            ObjectProvider<EvaluationMetrics> evaluationMetricsProvider,
            ObjectProvider<SqlOptzCacheFactory> cacheFactoryProvider) {
        this.propertiesProvider = propertiesProvider;
        this.parserProvider = parserProvider;
        this.registryProvider = registryProvider;
        this.modeResolverProvider = modeResolverProvider;
        this.runtimeControlProvider = runtimeControlProvider;
        this.publisherProvider = publisherProvider;
        this.explainMetricsProvider = explainMetricsProvider;
        this.evaluationMetricsProvider = evaluationMetricsProvider;
        this.cacheFactoryProvider = cacheFactoryProvider;
    }

    @Override
    public void setBeanFactory(BeanFactory beanFactory) throws BeansException {
        if (beanFactory instanceof ConfigurableListableBeanFactory clbf) {
            this.beanFactory = clbf;
        }
    }

    /**
     * Unwraps {@link SmartDataSourceProxy} on {@code SpringLiquibase} before its
     * {@code afterPropertiesSet()} runs DDL migrations, so startup migrations never fail when
     * {@code GUARD_READ_ONLY} or {@code GUARD_MULTI_STATEMENT} is enforcing.
     */
    @Override
    public Object postProcessBeforeInitialization(Object bean, String beanName) throws BeansException {
        if (SPRING_LIQUIBASE_CLASS.equals(bean.getClass().getName())) {
            SqlOptzProperties props = propertiesProvider.getObject();
            if (props.getDatasource().isUnwrapForMigrations()) {
                unwrapLiquibaseDataSource(bean, beanName);
            }
        }
        return bean;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
        if (!(bean instanceof DataSource dataSource) || bean instanceof SmartDataSourceProxy) {
            return bean;
        }
        SqlOptzProperties props = propertiesProvider.getObject();
        if (!props.isEnabled() || isExcludedDataSource(beanName, props)) {
            return bean;
        }

        SqlStatementParser parser = parserProvider.getObject();
        FindingPublisher publisher = publisherProvider.getIfAvailable();
        SqlOptzCacheFactory cacheFactory = cacheFactoryProvider != null
                ? cacheFactoryProvider.getIfAvailable(SqlOptzCacheFactory::defaultFactory)
                : SqlOptzCacheFactory.defaultFactory();

        SchemaMetadata metadata;
        if (props.getMetadata().isEnabled()) {
            JdbcMetadataExtractor extractor = JdbcMetadataExtractor.nonBlocking(
                    dataSource,
                    props.getMetadata().getCacheTtl(),
                    props.getMetadata().getMaxCacheSize(),
                    cacheFactory);
            JdbcMetadataExtractor previousExtractor = metadataExtractorsByBean.put(beanName, extractor);
            if (previousExtractor != null) {
                previousExtractor.close();
            }
            metadata = extractor;
        } else {
            metadata = SchemaMetadata.EMPTY;
        }

        EvaluationMetrics evaluationMetrics = evaluationMetricsProvider.getIfAvailable(() -> EvaluationMetrics.NOOP);
        RuntimeControl runtimeControl = runtimeControlProvider.getIfAvailable(
                () -> RuntimeControl.defaultControl(props.isDryRun()));

        RuleEngine engine = new RuleEngine(
                parser,
                registryProvider.getObject(),
                modeResolverProvider.getObject(),
                Clock.systemUTC(),
                runtimeControl,
                metadata,
                evaluationMetrics);

        AsyncExplainAnalyzer explainAnalyzer = null;
        ExplainConfig explainConfig = props.getExplain().toExplainConfig();
        if (explainConfig.enabled()) {
            ExplainMetrics explainMetrics = explainMetricsProvider.getIfAvailable(() -> ExplainMetrics.NOOP);
            explainAnalyzer = new AsyncExplainAnalyzer(
                    dataSource, parser, publisher, explainConfig, explainMetrics, metadata, cacheFactory);
            AsyncExplainAnalyzer previous = explainAnalyzersByBean.put(beanName, explainAnalyzer);
            if (previous != null) {
                previous.close();
            }
        }

        return new SmartDataSourceProxy(
                dataSource,
                engine,
                publisher,
                explainAnalyzer,
                props.getTransaction().toTransactionMonitorConfig());
    }

    private boolean isExcludedDataSource(String beanName, SqlOptzProperties props) {
        if (props.getDatasource().getExcludeBeanNames().contains(beanName)) {
            LOG.info("skipping sql-optz proxy for excluded DataSource bean '{}'", beanName);
            return true;
        }
        if (!props.getDatasource().isUnwrapForMigrations() || beanFactory == null) {
            return false;
        }
        if (hasAnnotationOnBean(beanName, FLYWAY_DS_ANNOTATION)
                || hasAnnotationOnBean(beanName, LIQUIBASE_DS_ANNOTATION)) {
            LOG.info("skipping sql-optz proxy for migration DataSource bean '{}'", beanName);
            return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private boolean hasAnnotationOnBean(String beanName, String annotationClassName) {
        try {
            Class<? extends java.lang.annotation.Annotation> annClass =
                    (Class<? extends java.lang.annotation.Annotation>) Class.forName(
                            annotationClassName, false, getClass().getClassLoader());
            return beanFactory.findAnnotationOnBean(beanName, annClass) != null;
        } catch (ClassNotFoundException | RuntimeException ignored) {
            return false;
        }
    }

    private static void unwrapLiquibaseDataSource(Object liquibaseBean, String beanName) {
        try {
            Method getDs = liquibaseBean.getClass().getMethod("getDataSource");
            Object ds = getDs.invoke(liquibaseBean);
            if (ds instanceof SmartDataSourceProxy proxy) {
                Method setDs = liquibaseBean.getClass().getMethod("setDataSource", DataSource.class);
                setDs.invoke(liquibaseBean, proxy.delegate());
                LOG.info("unwrapped SmartDataSourceProxy for Liquibase bean '{}' migrations", beanName);
            }
        } catch (Exception e) {
            LOG.warn("could not unwrap DataSource for Liquibase bean '{}': {}", beanName, e.getMessage());
        }
    }

    /**
     * Runs bulk {@code @sqloptz:*} tag warm-up AFTER all singleton beans (including Flyway and
     * Liquibase migrations) have initialized so newly migrated tables and comments are included.
     */
    @Override
    public void afterSingletonsInstantiated() {
        SqlOptzProperties props = propertiesProvider.getIfAvailable();
        if (props == null || !props.isEnabled() || !props.getMetadata().isWarmupTaggedTables()) {
            return;
        }
        for (JdbcMetadataExtractor extractor : metadataExtractorsByBean.values()) {
            extractor.warmUpTaggedTables();
        }
    }

    @Override
    public void destroy() {
        for (AsyncExplainAnalyzer analyzer : explainAnalyzersByBean.values()) {
            analyzer.close();
        }
        explainAnalyzersByBean.clear();
        for (JdbcMetadataExtractor extractor : metadataExtractorsByBean.values()) {
            extractor.close();
        }
        metadataExtractorsByBean.clear();
    }
}
