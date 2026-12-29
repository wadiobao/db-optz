package io.github.wadiobao.dboptz.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
import io.github.wadiobao.dboptz.jdbc.proxy.SmartDataSourceProxy;
import io.github.wadiobao.dboptz.metrics.MicrometerOptzMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Proxy;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;

class DbOptzAutoConfigurationTest {

    @Test
    void wrapsDataSourceAndRegistersDefaultRules() {
        try (AnnotationConfigApplicationContext ctx = createContext(Map.of(
                "db-optz.default-mode", "ENFORCE",
                "db-optz.read-only", "true",
                "db-optz.metadata.enabled", "false"), SampleDataSourceConfig.class)) {

            DataSource ds = ctx.getBean(DataSource.class);
            assertThat(ds).isInstanceOf(SmartDataSourceProxy.class);

            RuleRegistry registry = ctx.getBean(RuleRegistry.class);
            assertThat(registry.rules())
                    .extracting(SqlRule::id)
                    .contains(
                            "GUARD_MULTI_STATEMENT",
                            "GUARD_READ_ONLY",
                            "GUARD_WRITE_WITHOUT_WHERE",
                            "LINT_SELECT_STAR",
                            "LINT_LEADING_WILDCARD",
                            "LINT_LARGE_OFFSET",
                            "LINT_FUNCTION_ON_INDEXED_COLUMN");

            ModeResolver resolver = ctx.getBean(ModeResolver.class);
            assertThat(resolver.modeOf(registry.rules().get(0))).isEqualTo(Mode.ENFORCE);
        }
    }

    @Test
    void registersCustomUserRuleBeans() {
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of("db-optz.metadata.enabled", "false"),
                SampleDataSourceConfig.class,
                CustomRuleConfig.class)) {

            RuleRegistry registry = ctx.getBean(RuleRegistry.class);
            assertThat(registry.rules()).extracting(SqlRule::id).contains("LINT_CUSTOM_RULE");
        }
    }

    @Test
    void wiresMicrometerMetricsAndExplainWhenMeterRegistryPresent() throws Exception {
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of(
                        "db-optz.metadata.enabled", "false",
                        "db-optz.explain.enabled", "true"),
                SampleDataSourceConfig.class,
                MetricsConfig.class)) {

            DataSource ds = ctx.getBean(DataSource.class);
            assertThat(ds).isInstanceOf(SmartDataSourceProxy.class);
            assertThat(ctx.getBean(MicrometerOptzMetrics.class)).isNotNull();
            MeterRegistry registry = ctx.getBean(MeterRegistry.class);
            assertThat(registry.find("dboptz.parser.cache.hits").functionCounter()).isNotNull();

            // Executing a statement through the wrapped DataSource increments evaluation counters
            try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
                stmt.executeQuery("SELECT 1");
            }
            assertThat(registry.get("dboptz.evaluations.total").tag("outcome", "allowed").counter().count())
                    .isEqualTo(1.0);
        }
    }

    @Test
    void registersFintechRulesAndAuditListenerFromProperties() {
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of(
                        "db-optz.metadata.enabled", "false",
                        "db-optz.packs.fintech.ledger-tables[0]", "ledger_entries",
                        "db-optz.packs.fintech.pii-enabled", "true",
                        "db-optz.audit.enabled", "true"),
                SampleDataSourceConfig.class)) {

            RuleRegistry registry = ctx.getBean(RuleRegistry.class);
            assertThat(registry.rules())
                    .extracting(SqlRule::id)
                    .contains("GUARD_LEDGER_APPEND_ONLY", "LINT_PII_COLUMN_ACCESS");
        }
    }

    @Test
    void doesNotWrapWhenDisabled() {
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of("db-optz.enabled", "false"),
                SampleDataSourceConfig.class)) {

            DataSource ds = ctx.getBean(DataSource.class);
            assertThat(ds).isNotInstanceOf(SmartDataSourceProxy.class);
        }
    }

    @Test
    void autoRegistersReadOnlyGuardRuleWhenConfiguredInRulesWithoutReadOnlyFlag() throws Exception {
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of(
                        "db-optz.metadata.enabled", "false",
                        "db-optz.read-only", "false",
                        "db-optz.rules.GUARD_READ_ONLY", "ENFORCE"),
                SampleDataSourceConfig.class)) {

            RuleRegistry registry = ctx.getBean(RuleRegistry.class);
            assertThat(registry.rules()).extracting(SqlRule::id).contains("GUARD_READ_ONLY");

            DataSource ds = ctx.getBean(DataSource.class);
            try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
                assertThatThrownBy(() -> stmt.executeUpdate("DELETE FROM users WHERE id = 1"))
                        .isInstanceOf(SqlGuardViolationException.class)
                        .hasMessageContaining("GUARD_READ_ONLY");
            }
        }
    }

    @Test
    void allowsExplicitGuardReadOnlyOffWithoutRegisteringIt() {
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of(
                        "db-optz.metadata.enabled", "false",
                        "db-optz.read-only", "false",
                        "db-optz.rules.GUARD_READ_ONLY", "OFF"),
                SampleDataSourceConfig.class)) {

            RuleRegistry registry = ctx.getBean(RuleRegistry.class);
            assertThat(registry.rules()).extracting(SqlRule::id).doesNotContain("GUARD_READ_ONLY");
        }
    }

    @Test
    void failsFastOnUnknownRuleIdInRulesConfiguration() {
        assertThatThrownBy(() -> {
            try (AnnotationConfigApplicationContext ignored = createContext(
                    Map.of(
                            "db-optz.metadata.enabled", "false",
                            "db-optz.rules.GUARD_TYPO_NON_EXISTENT", "ENFORCE"),
                    SampleDataSourceConfig.class)) {
                // should fail during context refresh
            }
        }).hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasStackTraceContaining("GUARD_TYPO_NON_EXISTENT");
    }

    @Test
    void threadsConfiguredSqlDialectIntoParserConfigForDialectAwareParsing() {
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of(
                        "db-optz.metadata.enabled", "false",
                        "db-optz.dialect", "generic"),
                SampleDataSourceConfig.class)) {
            io.github.wadiobao.dboptz.sql.api.parse.ParserConfig cfg =
                    ctx.getBean(io.github.wadiobao.dboptz.sql.api.parse.ParserConfig.class);
            io.github.wadiobao.dboptz.sql.api.parse.SqlStatementParser parser =
                    ctx.getBean(io.github.wadiobao.dboptz.sql.api.parse.SqlStatementParser.class);
            assertThat(cfg.dialectKey()).isEqualTo("generic");
            // Security P0 #10: MySQL executable comment fails closed on generic dialect
            assertThat(parser.parse("SELECT 1 /*!50000 ; DELETE FROM users */").parsed()).isFalse();
        }
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of(
                        "db-optz.metadata.enabled", "false",
                        "db-optz.dialect", "postgresql"),
                SampleDataSourceConfig.class)) {
            io.github.wadiobao.dboptz.sql.api.parse.ParserConfig cfg =
                    ctx.getBean(io.github.wadiobao.dboptz.sql.api.parse.ParserConfig.class);
            assertThat(cfg.dialectKey()).isEqualTo("postgresql");
        }
    }

    private static AnnotationConfigApplicationContext createContext(Map<String, Object> props, Class<?>... configs) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", props));
        // Register user configurations before auto-configuration, matching Spring Boot's order.
        for (Class<?> cfg : configs) {
            ctx.register(cfg);
        }
        ctx.register(DbOptzKernelAutoConfiguration.class, DbOptzSqlAutoConfiguration.class);
        ctx.refresh();
        return ctx;
    }

    @Configuration
    static class SampleDataSourceConfig {
        @Bean
        DataSource dataSource() {
            ClassLoader cl = getClass().getClassLoader();
            java.sql.Statement stubStmt = (java.sql.Statement) Proxy.newProxyInstance(
                    cl, new Class<?>[] {java.sql.Statement.class}, (p, m, a) -> null);
            java.sql.Connection stubConn = (java.sql.Connection) Proxy.newProxyInstance(
                    cl, new Class<?>[] {java.sql.Connection.class}, (p, m, a) -> {
                        if ("createStatement".equals(m.getName())) {
                            return stubStmt;
                        }
                        return null;
                    });
            return (DataSource) Proxy.newProxyInstance(
                    cl,
                    new Class<?>[] {DataSource.class},
                    (p, m, a) -> "getConnection".equals(m.getName()) ? stubConn : null);
        }
    }

    @Configuration
    static class MetricsConfig {
        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }
    }

    @Configuration
    static class CustomRuleConfig {
        @Bean
        SqlRule customRule() {
            return new SqlRule() {
                @Override
                public String id() {
                    return "LINT_CUSTOM_RULE";
                }

                @Override
                public RuleCategory category() {
                    return RuleCategory.LINT;
                }

                @Override
                public RuleResult detect(RuleContext context) {
                    return RuleResult.pass();
                }
            };
        }
    }
}
