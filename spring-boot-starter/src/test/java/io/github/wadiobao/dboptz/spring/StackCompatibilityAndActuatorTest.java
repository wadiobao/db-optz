package io.github.wadiobao.dboptz.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException;
import io.github.wadiobao.dboptz.jdbc.proxy.SmartDataSourceProxy;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.flyway.FlywayConfigurationCustomizer;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;

class StackCompatibilityAndActuatorTest {

    @Test
    void excludesFlywayDataSourceBeanAndUnwrapsSharedDataSourceForFlyway() {
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of(
                        "db-optz.default-mode", "ENFORCE",
                        "db-optz.read-only", "true",
                        "db-optz.metadata.enabled", "false"),
                MultiDataSourceConfig.class)) {

            DataSource appDs = ctx.getBean("dataSource", DataSource.class);
            DataSource flywayDs = ctx.getBean("flywayDataSource", DataSource.class);

            assertThat(appDs).isInstanceOf(SmartDataSourceProxy.class);
            assertThat(flywayDs).isNotInstanceOf(SmartDataSourceProxy.class);

            // When Flyway shares the primary wrapped DataSource, the customizer unwraps it
            FlywayConfigurationCustomizer customizer = ctx.getBean(FlywayConfigurationCustomizer.class);
            FluentConfiguration flywayConfig = Flyway.configure().dataSource(appDs);
            customizer.customize(flywayConfig);
            assertThat(flywayConfig.getDataSource()).isNotInstanceOf(SmartDataSourceProxy.class);
            assertThat(flywayConfig.getDataSource()).isSameAs(((SmartDataSourceProxy) appDs).delegate());
        }
    }

    @Test
    void wrapsHikariDataSourceAndBlocksVendorUnwrapByDefaultUnlessOptedIn() throws Exception {
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of("db-optz.metadata.enabled", "false"),
                HikariTestConfig.class)) {

            DataSource ds = ctx.getBean(DataSource.class);
            assertThat(ds).isInstanceOf(SmartDataSourceProxy.class);
            assertThat(ds.isWrapperFor(SmartDataSourceProxy.class)).isTrue();
            assertThat(ds.isWrapperFor(DataSource.class)).isTrue();
            assertThat(ds.isWrapperFor(HikariDataSource.class)).isFalse();
            assertThatThrownBy(() -> ds.unwrap(HikariDataSource.class))
                    .isInstanceOf(SQLException.class);
        }

        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of(
                        "db-optz.metadata.enabled", "false",
                        "db-optz.datasource.allow-vendor-unwrap", "true"),
                HikariTestConfig.class)) {

            DataSource ds = ctx.getBean(DataSource.class);
            assertThat(ds).isInstanceOf(SmartDataSourceProxy.class);
            assertThat(ds.isWrapperFor(HikariDataSource.class)).isTrue();
            assertThat(ds.unwrap(HikariDataSource.class)).isInstanceOf(HikariDataSource.class);
        }
    }

    @Test
    void actuatorWriteOperationsAreDisabledByDefault() {
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of(
                        "db-optz.default-mode", "ENFORCE",
                        "db-optz.metadata.enabled", "false",
                        "db-optz.testing.record-findings", "true"),
                MultiDataSourceConfig.class)) {

            DbOptzActuatorEndpoint endpoint = ctx.getBean(DbOptzActuatorEndpoint.class);
            var recorder = ctx.getBean(io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder.class);

            Map<String, Object> status = endpoint.status();
            assertThat(status.get("enabled")).isEqualTo(true);
            assertThat(status.get("allowWrite")).isEqualTo(false);

            assertThatThrownBy(() -> endpoint.update(false, true, null, null, null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("allow-write");

            // RuntimeControl must remain unchanged and rejected mutation must be audited
            Map<String, Object> after = endpoint.status();
            assertThat(after.get("enabled")).isEqualTo(true);
            assertThat(after.get("dryRun")).isEqualTo(false);
            assertThat(recorder.findings()).anyMatch(f -> f.ruleId().equals("ENGINE_CONTROL_CHANGE"));
        }
    }

    @Test
    void actuatorKillSwitchAndDryRunControlProxyLiveWithoutRestart() throws Exception {
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of(
                        "db-optz.default-mode", "ENFORCE",
                        "db-optz.metadata.enabled", "false",
                        "db-optz.actuator.allow-write", "true"),
                MultiDataSourceConfig.class)) {

            DataSource ds = ctx.getBean("dataSource", DataSource.class);
            DbOptzActuatorEndpoint endpoint = ctx.getBean(DbOptzActuatorEndpoint.class);

            // 1. Blocked initially
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                assertThatThrownBy(() -> s.executeUpdate("DELETE FROM users"))
                        .isInstanceOf(SqlGuardViolationException.class);
            }

            // 2. Toggle dryRun=true via Actuator -> allowed without restart
            Map<String, Object> dryStatus = endpoint.update(null, true, null, null, null);
            assertThat(dryStatus.get("dryRun")).isEqualTo(true);
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.executeUpdate("DELETE FROM users");
            }

            // 3. Re-enable enforcement, then downgrade single rule via Actuator
            endpoint.update(null, false, "GUARD_WRITE_WITHOUT_WHERE", Mode.OBSERVE, null);
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.executeUpdate("DELETE FROM users");
                assertThatThrownBy(() -> s.execute("SELECT 1; DROP TABLE users"))
                        .isInstanceOf(SqlGuardViolationException.class);
            }

            // 4. Emergency kill-switch enabled=false -> lets everything through immediately
            Map<String, Object> offStatus = endpoint.update(false, null, null, null, true);
            assertThat(offStatus.get("enabled")).isEqualTo(false);
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.execute("SELECT 1; DROP TABLE users");
            }
        }
    }

    @Test
    void handlesLargeOrmGeneratedQueriesWithinConfiguredMaxLength() throws Exception {
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of(
                        "db-optz.default-mode", "ENFORCE",
                        "db-optz.metadata.enabled", "false",
                        "db-optz.parser.max-sql-length", "200000"),
                MultiDataSourceConfig.class)) {

            DataSource ds = ctx.getBean("dataSource", DataSource.class);
            StringBuilder cols = new StringBuilder();
            for (int i = 0; i < 150; i++) {
                if (i > 0) {
                    cols.append(", ");
                }
                cols.append("u1_0.col_").append(i);
            }
            String hibernateStyleSql = "SELECT " + cols + " FROM users u1_0 WHERE u1_0.id = ? AND u1_0.tenant_id = ?";

            try (Connection c = ds.getConnection();
                    var ps = c.prepareStatement(hibernateStyleSql)) {
                ps.setLong(1, 1L);
                ps.setLong(2, 99L);
                ps.executeQuery();
            }
        }
    }

    @Test
    void actuatorRejectsUnknownRuleIdsAtomicallyWithoutPartialMutationsAndAuditsControlChanges() {
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of("db-optz.metadata.enabled", "false",
                        "db-optz.actuator.allow-write", "true",
                        "db-optz.testing.record-findings", "true"),
                MultiDataSourceConfig.class)) {
            DbOptzActuatorEndpoint endpoint = ctx.getBean(DbOptzActuatorEndpoint.class);
            var recorder = ctx.getBean(io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder.class);

            // Seed a valid override so we can verify clearOverrides=true is not applied on rejected requests
            endpoint.update(null, null, "LINT_SELECT_STAR", Mode.OFF, null);

            // Rejected request with enabled=false, dryRun=true, clearOverrides=true, and invalid ruleId
            // must leave ALL RuntimeControl fields untouched (no partial mutation)
            assertThatThrownBy(() -> endpoint.update(false, true, "NON_EXISTENT_RULE_XYZ", Mode.OFF, true))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Unknown ruleId");

            Map<String, Object> afterInvalidRule = endpoint.status();
            assertThat(afterInvalidRule.get("enabled")).isEqualTo(true);
            assertThat(afterInvalidRule.get("dryRun")).isEqualTo(false);
            assertThat(afterInvalidRule.get("modeOverrides")).isEqualTo(Map.of("LINT_SELECT_STAR", Mode.OFF));

            // Rejected request with mode specified but no ruleId must also leave state untouched
            assertThatThrownBy(() -> endpoint.update(false, null, null, Mode.OFF, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ruleId");
            assertThat(endpoint.status().get("enabled")).isEqualTo(true);

            endpoint.update(false, null, null, null, null);
            assertThat(recorder.findings()).anyMatch(f -> f.ruleId().equals("ENGINE_CONTROL_CHANGE"));
        }
    }

    private static AnnotationConfigApplicationContext createContext(Map<String, Object> props, Class<?>... configs) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", props));
        for (Class<?> cfg : configs) {
            ctx.register(cfg);
        }
        ctx.register(DbOptzKernelAutoConfiguration.class, DbOptzSqlAutoConfiguration.class);
        ctx.refresh();
        return ctx;
    }

    @Configuration
    static class MultiDataSourceConfig {
        @Bean
        DataSource dataSource() {
            return stubDataSource();
        }

        @Bean
        DataSource flywayDataSource() {
            return stubDataSource();
        }
    }

    @Configuration
    static class HikariTestConfig {
        @Bean(destroyMethod = "close")
        HikariDataSource dataSource() {
            HikariConfig cfg = new HikariConfig();
            cfg.setDataSource(stubDataSource());
            cfg.setInitializationFailTimeout(-1);
            return new HikariDataSource(cfg);
        }
    }

    private static DataSource stubDataSource() {
        ClassLoader cl = StackCompatibilityAndActuatorTest.class.getClassLoader();
        Statement stmt = (Statement) Proxy.newProxyInstance(
                cl, new Class<?>[] {Statement.class}, (p, m, a) -> m.getReturnType() == boolean.class ? false : 0);
        java.sql.PreparedStatement ps = (java.sql.PreparedStatement) Proxy.newProxyInstance(
                cl, new Class<?>[] {java.sql.PreparedStatement.class},
                (p, m, a) -> m.getReturnType() == boolean.class ? false : null);
        Connection conn = (Connection) Proxy.newProxyInstance(cl, new Class<?>[] {Connection.class}, (p, m, a) -> {
            if ("createStatement".equals(m.getName())) {
                return stmt;
            }
            if ("prepareStatement".equals(m.getName())) {
                return ps;
            }
            return m.getReturnType() == boolean.class ? false : null;
        });
        return (DataSource) Proxy.newProxyInstance(
                cl, new Class<?>[] {DataSource.class}, (p, m, a) -> "getConnection".equals(m.getName()) ? conn : null);
    }
}
