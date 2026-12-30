package io.github.wadiobao.dboptz.spring;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.sql.api.Effects;
import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementKind;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.api.parse.SqlParserBackend;
import io.github.wadiobao.dboptz.sql.api.parse.SqlStatementParser;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;

/**
 * Verifies Spring Boot auto-discovery of pluggable {@code db-optz-pack-*} modules under
 * {@code db-optz.packs.*} and custom {@link SqlParserBackend} bean overriding.
 */
class RulePackAutoDiscoveryTest {

    @Test
    void autoDiscoversSaasAiSandboxAndFintechPacksViaUnifiedPacksNamespace() {
        try (AnnotationConfigApplicationContext ctx = createContext(Map.ofEntries(
                Map.entry("db-optz.metadata.enabled", "false"),
                Map.entry("db-optz.packs.saas.enabled", "true"),
                Map.entry("db-optz.packs.saas.tenant-column", "tenant_id"),
                Map.entry("db-optz.packs.saas.tenant-tables[0]", "orders"),
                Map.entry("db-optz.packs.saas.allow-multi-tenant-in", "false"),
                Map.entry("db-optz.packs.ai-sandbox.enabled", "true"),
                Map.entry("db-optz.packs.ai-sandbox.max-rows", "250"),
                Map.entry("db-optz.packs.ai-sandbox.max-offset", "5000"),
                Map.entry("db-optz.packs.ai-sandbox.max-set-operations", "2"),
                Map.entry("db-optz.packs.ai-sandbox.allowed-tables[0]", "orders_summary"),
                Map.entry("db-optz.packs.fintech.ledger-tables[0]", "ledger_entries"),
                Map.entry("db-optz.packs.fintech.balance-columns[0]", "wallets.balance"),
                Map.entry("db-optz.packs.fintech.pii-enabled", "true"),
                Map.entry("db-optz.packs.fintech.pii-max-export-rows", "100"),
                Map.entry("db-optz.packs.fintech.pii-audit-reads", "true"),
                Map.entry("db-optz.packs.fintech.pii-ignore-count-and-null-checks", "true")))) {

            RuleRegistry registry = ctx.getBean(RuleRegistry.class);
            assertThat(registry.rules()).extracting(SqlRule::id)
                    .contains(
                            "GUARD_TENANT_ISOLATION",
                            "GUARD_TENANT_INSERT_REQUIRED",
                            "GUARD_AI_SANDBOX",
                            "GUARD_COMPLEXITY_BUDGET",
                            "GUARD_LEDGER_APPEND_ONLY",
                            "GUARD_BALANCE_ATOMIC_UPDATE",
                            "LINT_PII_COLUMN_ACCESS",
                            "GUARD_PII_BULK_EXPORT",
                            "AUDIT_PII_READ");

            DbOptzActuatorEndpoint endpoint = ctx.getBean(DbOptzActuatorEndpoint.class);
            Map<String, Object> status = endpoint.status();
            assertThat(status).containsKey("parserCache");
        }
    }

    @Test
    void fintechPackBlockingPiiAndDialectPropertyBindCleanly() {
        try (AnnotationConfigApplicationContext ctx = createContext(Map.of(
                "db-optz.dialect", "postgresql",
                "db-optz.metadata.enabled", "false",
                "db-optz.packs.fintech.ledger-tables[0]", "ledger_entries",
                "db-optz.packs.fintech.pii-enabled", "true",
                "db-optz.packs.fintech.pii-blocking", "true"))) {

            RuleRegistry registry = ctx.getBean(RuleRegistry.class);
            assertThat(registry.rules()).extracting(SqlRule::id)
                    .contains("GUARD_LEDGER_APPEND_ONLY", "GUARD_PII_COLUMN_ACCESS");
            assertThat(ctx.getBean(DbOptzProperties.class).getDialect()).isEqualTo("postgresql");
        }
    }

    @Test
    void customSqlParserBackendBeanOverridesDefaultJSqlParser() {
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of("db-optz.metadata.enabled", "false"),
                CustomBackendConfig.class)) {

            SqlStatementParser parser = ctx.getBean(SqlStatementParser.class);
            assertThat(parser).isInstanceOf(CachingSqlParser.class);
            assertThat(((CachingSqlParser) parser).backendName()).isEqualTo("custom-pg-query");
            assertThat(parser.parse("ANY CUSTOM PG SYNTAX").parsed()).isTrue();
        }
    }

    @Test
    void endToEndJdbcProxyEnforcesRuntimeOptzTenantContextAgainstIdorAndBatchSnuckRows() throws Exception {
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.ofEntries(
                        Map.entry("db-optz.rules.GUARD_TENANT_ISOLATION", "ENFORCE"),
                        Map.entry("db-optz.rules.GUARD_TENANT_INSERT_REQUIRED", "ENFORCE"),
                        Map.entry("db-optz.metadata.enabled", "false"),
                        Map.entry("db-optz.packs.saas.enabled", "true"),
                        Map.entry("db-optz.packs.saas.tenant-column", "tenant_id"),
                        Map.entry("db-optz.packs.saas.tenant-tables[0]", "orders"),
                        Map.entry("db-optz.packs.saas.require-tenant-context", "true")),
                StubDataSourceConfig.class)) {

            javax.sql.DataSource proxy = ctx.getBean(javax.sql.DataSource.class);
            assertThat(proxy).isInstanceOf(io.github.wadiobao.dboptz.jdbc.proxy.SmartDataSourceProxy.class);

            // Missing context -> blocked fail-closed under require-tenant-context=true
            try (java.sql.Connection conn = proxy.getConnection();
                    java.sql.PreparedStatement ps = conn.prepareStatement("SELECT id FROM orders WHERE tenant_id = ?")) {
                ps.setLong(1, 1L);
                org.assertj.core.api.Assertions.assertThatThrownBy(ps::executeQuery)
                        .isInstanceOf(io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException.class);
            }

            try (io.github.wadiobao.dboptz.kernel.api.OptzTenantContext.Scope ignored =
                    io.github.wadiobao.dboptz.kernel.api.OptzTenantContext.open(1L);
                    java.sql.Connection conn = proxy.getConnection()) {
                // Matching parameter -> allowed
                try (java.sql.PreparedStatement ps = conn.prepareStatement(
                        "SELECT id FROM orders WHERE tenant_id = ? AND id = ?")) {
                    ps.setLong(1, 1L);
                    ps.setLong(2, 999L);
                    ps.executeQuery();
                }

                // IDOR: wrong tenant parameter -> blocked!
                try (java.sql.PreparedStatement ps = conn.prepareStatement(
                        "SELECT id FROM orders WHERE tenant_id = ? AND id = ?")) {
                    ps.setLong(1, 2L);
                    ps.setLong(2, 999L);
                    org.assertj.core.api.Assertions.assertThatThrownBy(ps::executeQuery)
                            .isInstanceOf(io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException.class)
                            .hasMessageContaining("IDOR");
                }

                // IDOR via PostgreSQL = ANY(?) array containing another tenant -> blocked!
                try (java.sql.PreparedStatement ps = conn.prepareStatement(
                        "SELECT id FROM orders WHERE tenant_id = ANY(?)")) {
                    ps.setArray(1, stubSqlArray(new Long[] {1L, 2L}));
                    org.assertj.core.api.Assertions.assertThatThrownBy(ps::executeQuery)
                            .isInstanceOf(io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException.class);
                }

                // IDOR inside row #2 of a PreparedStatement batch INSERT -> row #1 passes, row #2 blocked!
                try (java.sql.PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO orders (id, tenant_id) VALUES (?, ?)")) {
                    ps.setLong(1, 100L);
                    ps.setLong(2, 1L);
                    ps.addBatch();

                    ps.setLong(1, 101L);
                    ps.setLong(2, 2L);
                    org.assertj.core.api.Assertions.assertThatThrownBy(ps::addBatch)
                            .isInstanceOf(io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException.class);
                }
            }
        }
    }

    private static javax.sql.DataSource stubJdbcDataSource() {
        ClassLoader cl = RulePackAutoDiscoveryTest.class.getClassLoader();
        java.sql.ResultSet rs = (java.sql.ResultSet) java.lang.reflect.Proxy.newProxyInstance(
                cl, new Class<?>[] {java.sql.ResultSet.class}, (p, m, a) -> defaultReturn(m));
        java.sql.PreparedStatement ps = (java.sql.PreparedStatement) java.lang.reflect.Proxy.newProxyInstance(
                cl, new Class<?>[] {java.sql.PreparedStatement.class},
                (p, m, a) -> "executeQuery".equals(m.getName()) ? rs
                        : "execute".equals(m.getName()) ? Boolean.TRUE
                        : defaultReturn(m));
        java.sql.Connection conn = (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
                cl, new Class<?>[] {java.sql.Connection.class},
                (p, m, a) -> "prepareStatement".equals(m.getName()) ? ps : defaultReturn(m));
        return (javax.sql.DataSource) java.lang.reflect.Proxy.newProxyInstance(
                cl, new Class<?>[] {javax.sql.DataSource.class},
                (p, m, a) -> "getConnection".equals(m.getName()) ? conn : defaultReturn(m));
    }

    private static Object defaultReturn(java.lang.reflect.Method m) {
        if ("hashCode".equals(m.getName())) {
            return System.identityHashCode(m);
        }
        if ("equals".equals(m.getName())) {
            return Boolean.FALSE;
        }
        if ("toString".equals(m.getName())) {
            return "StubJdbcProxy";
        }
        Class<?> rt = m.getReturnType();
        if (rt == boolean.class) {
            return Boolean.FALSE;
        }
        if (rt == int.class) {
            return 0;
        }
        if (rt == long.class) {
            return 0L;
        }
        return null;
    }

    private static java.sql.Array stubSqlArray(Object[] values) {
        return (java.sql.Array) java.lang.reflect.Proxy.newProxyInstance(
                RulePackAutoDiscoveryTest.class.getClassLoader(),
                new Class<?>[] {java.sql.Array.class},
                (p, m, a) -> "getArray".equals(m.getName()) ? values : null);
    }

    private static AnnotationConfigApplicationContext createContext(
            Map<String, Object> properties, Class<?>... extraConfigs) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", properties));
        ctx.register(DbOptzKernelAutoConfiguration.class, DbOptzSqlAutoConfiguration.class);
        for (Class<?> cfg : extraConfigs) {
            ctx.register(cfg);
        }
        ctx.refresh();
        return ctx;
    }

    @Configuration
    static class StubDataSourceConfig {
        @Bean
        javax.sql.DataSource dataSource() {
            return stubJdbcDataSource();
        }
    }

    @Configuration
    static class CustomBackendConfig {
        @Bean
        SqlParserBackend customBackend() {
            return new SqlParserBackend() {
                @Override
                public String name() {
                    return "custom-pg-query";
                }

                @Override
                public SqlStatementInfo parseUncached(String sql, String fingerprint, ParserConfig config) {
                    StatementInfo stmt = new StatementInfo(
                            StatementKind.SELECT, Set.of("demo"), false, false, false,
                            new Effects(true, true, false, false, false, false, false, Set.of()));
                    return new SqlStatementInfo(ParseStatus.OK, List.of(stmt), null, false, fingerprint);
                }
            };
        }
    }
}
