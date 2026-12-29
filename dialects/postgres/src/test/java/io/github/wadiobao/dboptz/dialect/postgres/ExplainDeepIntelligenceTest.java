package io.github.wadiobao.dboptz.dialect.postgres;

import io.github.wadiobao.dboptz.jdbc.explain.AsyncExplainAnalyzer;
import io.github.wadiobao.dboptz.jdbc.metadata.JdbcMetadataExtractor;
import io.github.wadiobao.dboptz.jdbc.proxy.SmartDataSourceProxy;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.sql.api.explain.ExplainConfig;
import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics.Result;
import io.github.wadiobao.dboptz.sql.api.explain.PlanNode;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableStatsMetadata;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class ExplainDeepIntelligenceTest {

    @Test
    void detectsHighCostSortNestedLoopInefficientIndexFilterAndStaleStats() {
        String planJson = """
                [
                  {
                    "Plan": {
                      "Node Type": "Sort",
                      "Startup Cost": 1200.5,
                      "Total Cost": 2450.8,
                      "Plan Rows": 15000,
                      "Plan Width": 64,
                      "Sort Key": ["orders.created_at DESC"],
                      "Plans": [
                        {
                          "Node Type": "Nested Loop",
                          "Join Type": "Inner",
                          "Startup Cost": 0.43,
                          "Total Cost": 1100.0,
                          "Plan Rows": 15000,
                          "Plan Width": 64,
                          "Plans": [
                            {
                              "Node Type": "Index Scan",
                              "Index Name": "idx_orders_tenant",
                              "Relation Name": "orders",
                              "Startup Cost": 0.43,
                              "Total Cost": 820.0,
                              "Plan Rows": 50,
                              "Index Cond": "(tenant_id = 1)",
                              "Filter": "(status = 'PAID')"
                            },
                            {
                              "Node Type": "Seq Scan",
                              "Relation Name": "customers",
                              "Startup Cost": 0.0,
                              "Total Cost": 300.0,
                              "Plan Rows": 500
                            }
                          ]
                        }
                      ]
                    }
                  }
                ]
                """;

        PlanNode root = PostgresExplainJsonParser.parse(planJson).orElseThrow();
        assertThat(root.sortKey()).containsExactly("orders.created_at DESC");

        TableMetadata staleCustomers = new TableMetadata(
                "public", "customers", Map.of(), List.of(), List.of(),
                new TableStatsMetadata(500L, 50_000L, 25_000L), List.of(), List.of());
        SchemaMetadata schema = (s, t) -> "customers".equalsIgnoreCase(t)
                ? Optional.of(staleCustomers) : Optional.empty();

        List<Result> recorded = new ArrayList<>();
        ExplainConfig config = new ExplainConfig(
                true, 1, 1.0, 60, Duration.ofMinutes(1), 1_000L, Duration.ofSeconds(1),
                500.0, 10_000L, 10.0);

        DataSource dummy = (DataSource) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {DataSource.class}, (p, m, a) -> null);

        try (AsyncExplainAnalyzer analyzer = new AsyncExplainAnalyzer(
                dummy, CachingSqlParser.create(ParserConfig.defaults()), null, config, recorded::add, schema,
                Clock.systemUTC(), io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory.defaultFactory(),
                PostgresExplainDialect.INSTANCE)) {
            List<Finding> findings = analyzer.analyzePlan(root, "abc123def456");

            assertThat(findings).extracting(Finding::ruleId).contains(
                    AsyncExplainAnalyzer.RULE_HIGH_COST_SORT,
                    AsyncExplainAnalyzer.RULE_NESTED_LOOP_HIGH_ROWS,
                    AsyncExplainAnalyzer.RULE_INEFFICIENT_INDEX_FILTER,
                    AsyncExplainAnalyzer.RULE_STALE_STATS);
            assertThat(recorded).contains(
                    Result.HIGH_COST_SORT,
                    Result.NESTED_LOOP_HIGH_ROWS,
                    Result.INEFFICIENT_INDEX_FILTER,
                    Result.STALE_STATS);
        }
    }

    @Test
    void sanitizesSortKeyLiteralsAndHandlesNestedBlockCommentsInPlaceholderRewrite() {
        String sanitized = AsyncExplainAnalyzer.sanitizeSortKeys(
                List.of("((ssn = '123-45-6789'::text)) DESC", "orders.created_at DESC"));
        assertThat(sanitized).doesNotContain("123-45-6789");
        assertThat(sanitized).isEqualTo("<expr>, orders.created_at DESC");

        // Nested PostgreSQL block comment containing '?' must not confuse placeholder rewriting
        PostgresExplainDialect.PlaceholderRewrite rewritten = PostgresExplainDialect.rewriteJdbcPlaceholders(
                "SELECT /* outer /* inner ? */ still comment ? */ id FROM users WHERE id = ?");
        assertThat(rewritten.parameterCount()).isEqualTo(1);
        assertThat(rewritten.sql()).endsWith("WHERE id = $1");
    }
}
