package io.github.wadiobao.dboptz.spring;

import io.github.wadiobao.dboptz.jdbc.explain.AsyncExplainAnalyzer;
import io.github.wadiobao.dboptz.jdbc.explain.ExplainDialect;
import io.github.wadiobao.dboptz.jdbc.explain.ExplainDialectLoader;
import io.github.wadiobao.dboptz.jdbc.metadata.JdbcMetadataExtractor;
import io.github.wadiobao.dboptz.jdbc.metadata.MetadataDialect;
import io.github.wadiobao.dboptz.jdbc.metadata.MetadataDialectLoader;
import io.github.wadiobao.dboptz.jdbc.proxy.SmartDataSourceProxy;
import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.sql.api.dialect.GenericSqlDialect;
import io.github.wadiobao.dboptz.sql.api.dialect.SqlDialect;
import io.github.wadiobao.dboptz.sql.api.dialect.SqlDialectLoader;
import io.github.wadiobao.dboptz.sql.api.explain.ExplainConfig;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.parse.SqlStatementParser;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
import java.lang.reflect.Method;
import java.time.Clock;
import java.util.Locale;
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
 * Wraps Spring-managed {@link DataSource} beans with {@link SmartDataSourceProxy}, resolves the
 * active {@link SqlDialect} / {@link MetadataDialect} / {@link ExplainDialect}, skips migration
 * DataSources ({@code @FlywayDataSource}, {@code @LiquibaseDataSource}), unwraps
 * {@code SpringLiquibase}, and runs bulk {@code @dboptz:*} / {@code @sqloptz:*} tag warm-up via
 * {@link SmartInitializingSingleton}.
 *
 * @since 0.1.0
 */
public final class DbOptzDataSourceBeanPostProcessor
        implements BeanPostProcessor, DisposableBean, BeanFactoryAware, SmartInitializingSingleton {

    private static final Logger LOG = LoggerFactory.getLogger(DbOptzDataSourceBeanPostProcessor.class);
    private static final String FLYWAY_DS_ANNOTATION =
            "org.springframework.boot.autoconfigure.flyway.FlywayDataSource";
    private static final String LIQUIBASE_DS_ANNOTATION =
            "org.springframework.boot.autoconfigure.liquibase.LiquibaseDataSource";
    private static final String SPRING_LIQUIBASE_CLASS =
            "liquibase.integration.spring.SpringLiquibase";

    private final ObjectProvider<DbOptzProperties> propertiesProvider;
    private final ObjectProvider<SqlStatementParser> parserProvider;
    private final ObjectProvider<RuleRegistry> registryProvider;
    private final ObjectProvider<ModeResolver> modeResolverProvider;
    private final ObjectProvider<RuntimeControl> runtimeControlProvider;
    private final ObjectProvider<FindingPublisher> publisherProvider;
    private final ObjectProvider<ExplainMetrics> explainMetricsProvider;
    private final ObjectProvider<EvaluationMetrics> evaluationMetricsProvider;
    private final ObjectProvider<OptzCacheFactory> cacheFactoryProvider;
    private final Map<String, AsyncExplainAnalyzer> explainAnalyzersByBean = new ConcurrentHashMap<>();
    private final Map<String, JdbcMetadataExtractor> metadataExtractorsByBean = new ConcurrentHashMap<>();
    private volatile ConfigurableListableBeanFactory beanFactory;

    public DbOptzDataSourceBeanPostProcessor(
            ObjectProvider<DbOptzProperties> propertiesProvider,
            ObjectProvider<SqlStatementParser> parserProvider,
            ObjectProvider<RuleRegistry> registryProvider,
            ObjectProvider<ModeResolver> modeResolverProvider,
            ObjectProvider<RuntimeControl> runtimeControlProvider,
            ObjectProvider<FindingPublisher> publisherProvider,
            ObjectProvider<ExplainMetrics> explainMetricsProvider,
            ObjectProvider<EvaluationMetrics> evaluationMetricsProvider,
            ObjectProvider<OptzCacheFactory> cacheFactoryProvider) {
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

    @Override
    public Object postProcessBeforeInitialization(Object bean, String beanName) throws BeansException {
        if (SPRING_LIQUIBASE_CLASS.equals(bean.getClass().getName())) {
            DbOptzProperties props = propertiesProvider.getObject();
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
        DbOptzProperties props = propertiesProvider.getObject();
        if (!props.isEnabled() || isExcludedDataSource(beanName, props)) {
            return bean;
        }

        SqlStatementParser parser = parserProvider.getObject();
        FindingPublisher publisher = publisherProvider.getIfAvailable();
        OptzCacheFactory cacheFactory = cacheFactoryProvider != null
                ? cacheFactoryProvider.getIfAvailable(OptzCacheFactory::defaultFactory)
                : OptzCacheFactory.defaultFactory();

        DialectTriple dialects = resolveDialects(props.getDialect());

        SchemaMetadata metadata;
        if (props.getMetadata().isEnabled()) {
            JdbcMetadataExtractor extractor = JdbcMetadataExtractor.nonBlocking(
                    dataSource,
                    props.getMetadata().getCacheTtl(),
                    props.getMetadata().getMaxCacheSize(),
                    cacheFactory,
                    dialects.metadataDialect);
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
                evaluationMetrics,
                dialects.sqlDialect);

        AsyncExplainAnalyzer explainAnalyzer = null;
        ExplainConfig explainConfig = SqlPropertiesMapper.toExplainConfig(props.getExplain());
        if (explainConfig.enabled()) {
            ExplainMetrics explainMetrics = explainMetricsProvider.getIfAvailable(() -> ExplainMetrics.NOOP);
            explainAnalyzer = new AsyncExplainAnalyzer(
                    dataSource, parser, publisher, explainConfig, explainMetrics,
                    metadata, cacheFactory, dialects.explainDialect);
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
                SqlPropertiesMapper.toTransactionMonitorConfig(props.getTransaction()),
                props.getDatasource().isAllowVendorUnwrap());
    }

    private record DialectTriple(
            SqlDialect sqlDialect,
            MetadataDialect metadataDialect,
            ExplainDialect explainDialect) {
    }

    private static DialectTriple resolveDialects(String configuredDialect) {
        String key = configuredDialect == null ? "auto" : configuredDialect.trim().toLowerCase(Locale.ROOT);
        if (key.isEmpty() || "auto".equals(key)) {
            return new DialectTriple(
                    SqlDialectLoader.defaultDialect(),
                    MetadataDialectLoader.defaultDialect(),
                    ExplainDialectLoader.defaultDialect());
        }
        SqlDialect sql = SqlDialectLoader.findById(key).orElse(GenericSqlDialect.INSTANCE);
        MetadataDialect meta = MetadataDialectLoader.findById(key).orElse(MetadataDialectLoader.NOOP);
        ExplainDialect explain = ExplainDialectLoader.findById(key).orElse(ExplainDialectLoader.NOOP);
        return new DialectTriple(sql, meta, explain);
    }

    private boolean isExcludedDataSource(String beanName, DbOptzProperties props) {
        if (props.getDatasource().getExcludeBeanNames().contains(beanName)) {
            LOG.info("skipping db-optz proxy for excluded DataSource bean '{}'", beanName);
            return true;
        }
        if (!props.getDatasource().isUnwrapForMigrations() || beanFactory == null) {
            return false;
        }
        if (hasAnnotationOnBean(beanName, FLYWAY_DS_ANNOTATION)
                || hasAnnotationOnBean(beanName, LIQUIBASE_DS_ANNOTATION)) {
            LOG.info("skipping db-optz proxy for migration DataSource bean '{}'", beanName);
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

    @Override
    public void afterSingletonsInstantiated() {
        DbOptzProperties props = propertiesProvider.getIfAvailable();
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
