package io.github.wadiobao.sqloptz.spring;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.sqloptz.api.Effects;
import io.github.wadiobao.sqloptz.api.ParseStatus;
import io.github.wadiobao.sqloptz.api.SqlRule;
import io.github.wadiobao.sqloptz.api.SqlStatementInfo;
import io.github.wadiobao.sqloptz.api.StatementInfo;
import io.github.wadiobao.sqloptz.api.StatementKind;
import io.github.wadiobao.sqloptz.api.parse.ParserConfig;
import io.github.wadiobao.sqloptz.api.parse.SqlParserBackend;
import io.github.wadiobao.sqloptz.api.parse.SqlStatementParser;
import io.github.wadiobao.sqloptz.engine.CachingSqlParser;
import io.github.wadiobao.sqloptz.engine.RuleRegistry;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;

/**
 * Verifies Spring Boot auto-discovery of pluggable {@code sql-optz-pack-*} modules under
 * {@code sql-optz.packs.*}, legacy {@code sql-optz.fintech.*} bridge, and custom
 * {@link SqlParserBackend} bean overriding.
 */
class RulePackAutoDiscoveryTest {

    @Test
    void autoDiscoversSaasAiSandboxAndFintechPacksViaUnifiedPacksNamespace() {
        try (AnnotationConfigApplicationContext ctx = createContext(Map.of(
                "sql-optz.metadata.enabled", "false",
                "sql-optz.packs.saas.enabled", "true",
                "sql-optz.packs.saas.tenant-column", "tenant_id",
                "sql-optz.packs.saas.tenant-tables[0]", "orders",
                "sql-optz.packs.ai-sandbox.enabled", "true",
                "sql-optz.packs.ai-sandbox.max-rows", "250",
                "sql-optz.packs.fintech.ledger-tables[0]", "ledger_entries",
                "sql-optz.packs.fintech.pii-enabled", "true"))) {

            RuleRegistry registry = ctx.getBean(RuleRegistry.class);
            assertThat(registry.rules()).extracting(SqlRule::id)
                    .contains(
                            "GUARD_TENANT_ISOLATION",
                            "GUARD_TENANT_INSERT_REQUIRED",
                            "GUARD_AI_SANDBOX",
                            "GUARD_COMPLEXITY_BUDGET",
                            "GUARD_LEDGER_APPEND_ONLY",
                            "LINT_PII_COLUMN_ACCESS");

            SqlOptzActuatorEndpoint endpoint = ctx.getBean(SqlOptzActuatorEndpoint.class);
            Map<String, Object> status = endpoint.status();
            assertThat(status).containsKey("parserCache");
        }
    }

    @Test
    void legacyFintechPropertiesBridgeToFintechPackAutomatically() {
        try (AnnotationConfigApplicationContext ctx = createContext(Map.of(
                "sql-optz.metadata.enabled", "false",
                "sql-optz.fintech.ledger-tables[0]", "ledger_entries",
                "sql-optz.fintech.pii-enabled", "true",
                "sql-optz.fintech.pii-blocking", "true"))) {

            RuleRegistry registry = ctx.getBean(RuleRegistry.class);
            assertThat(registry.rules()).extracting(SqlRule::id)
                    .contains("GUARD_LEDGER_APPEND_ONLY", "GUARD_PII_COLUMN_ACCESS");
        }
    }

    @Test
    void customSqlParserBackendBeanOverridesDefaultJSqlParser() {
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of("sql-optz.metadata.enabled", "false"),
                CustomBackendConfig.class)) {

            SqlStatementParser parser = ctx.getBean(SqlStatementParser.class);
            assertThat(parser).isInstanceOf(CachingSqlParser.class);
            assertThat(((CachingSqlParser) parser).backendName()).isEqualTo("custom-pg-query");
            assertThat(parser.parse("ANY CUSTOM PG SYNTAX").parsed()).isTrue();
        }
    }

    private static AnnotationConfigApplicationContext createContext(
            Map<String, Object> properties, Class<?>... extraConfigs) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", properties));
        ctx.register(SqlOptzAutoConfiguration.class);
        for (Class<?> cfg : extraConfigs) {
            ctx.register(cfg);
        }
        ctx.refresh();
        return ctx;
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
