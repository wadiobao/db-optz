package io.github.wadiobao.dboptz.jdbc.explain;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics;
import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.explain.ExplainConfig;
import io.github.wadiobao.dboptz.sql.api.explain.PlanNode;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableStatsMetadata;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.api.parse.SqlStatementParser;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class IndexDdlAndDiskSpillTest {

    private final SqlStatementParser parser = CachingSqlParser.create(ParserConfig.defaults());

    @Test
    void synthesizesEsrAndCoveringIncludeDdlWithToastAndHotUpdateGuardrails() {
        TableMetadata orders = new TableMetadata(
                "public",
                "orders",
                Map.of(
                        "id", new ColumnMetadata("id", "bigint", false, Map.of(), 8, Map.of()),
                        "tenant_id", new ColumnMetadata("tenant_id", "bigint", false, Map.of(), 8, Map.of()),
                        "status", new ColumnMetadata("status", "varchar(32)", false, Map.of(), 10, Map.of()),
                        "created_at", new ColumnMetadata("created_at", "timestamp without time zone", false, Map.of(), 8, Map.of()),
                        "amount", new ColumnMetadata("amount", "numeric(12,2)", false, Map.of(), 8, Map.of()),
                        "payload", new ColumnMetadata("payload", "jsonb", true, Map.of(), 1024, Map.of())),
                List.of("id", "tenant_id", "status", "created_at", "amount", "payload"),
                List.of(new IndexMetadata("orders_pkey", "btree", List.of("id"), Set.of(), true, true)),
                TableStatsMetadata.UNKNOWN, List.of(), List.of(), Map.of(), false);

        // E (tenant_id, status) -> S (created_at) -> R (amount) + INCLUDE (id)
        StatementInfo stmt = parser.parse(
                "SELECT id, created_at FROM orders WHERE tenant_id = ? AND status = ? AND amount > ? "
                        + "ORDER BY created_at DESC LIMIT 20").statements().get(0);

        Optional<String> ddl = IndexDdlAdvisor.suggestEsrIndex("orders", stmt, orders, "postgresql");
        assertThat(ddl).isPresent();
        // Single-column DESC omits DESC (free Index Scan Backward) and places E -> S -> R + INCLUDE(id)
        assertThat(ddl.get())
                .contains("CREATE INDEX CONCURRENTLY idx_orders_tenant_id_status_created_at_amount_cov")
                .contains("ON orders (tenant_id, status, created_at, amount) INCLUDE (id);")
                .contains("HOT updates");

        // When a TOAST column (jsonb) is projected, INCLUDE MUST be omitted
        StatementInfo toastStmt = parser.parse(
                "SELECT id, payload FROM orders WHERE tenant_id = ? AND status = ? ORDER BY created_at DESC")
                .statements().get(0);
        Optional<String> noToastInclude = IndexDdlAdvisor.suggestEsrIndex("orders", toastStmt, orders, "postgresql");
        assertThat(noToastInclude).isPresent();
        assertThat(noToastInclude.get()).doesNotContain("INCLUDE");

        // Multi-column mixed direction preserves ASC/DESC + NULLS LAST
        StatementInfo mixedSort = parser.parse(
                "SELECT id FROM orders WHERE tenant_id = ? ORDER BY status ASC, created_at DESC NULLS LAST")
                .statements().get(0);
        Optional<String> mixedDdl = IndexDdlAdvisor.suggestEsrIndex("orders", mixedSort, orders, "postgresql");
        assertThat(mixedDdl).isPresent();
        assertThat(mixedDdl.get()).contains("(tenant_id, status ASC, created_at DESC NULLS LAST)");

        // Audit: outermost scope wins over inner CTE referencing the same table, and single-value '=' precedes multi-value IN
        StatementInfo cteAndIn = parser.parse(
                "WITH tmp AS (SELECT id FROM orders WHERE amount > 10) "
                        + "SELECT id FROM orders WHERE status IN ('A', 'B') AND tenant_id = ? ORDER BY created_at DESC")
                .statements().get(0);
        Optional<String> outerDdl = IndexDdlAdvisor.suggestEsrIndex("orders", cteAndIn, orders, "postgresql");
        assertThat(outerDdl).isPresent();
        assertThat(outerDdl.get()).contains("ON orders (tenant_id, status, created_at)");
    }

    @Test
    void respects63ByteIdentifierLimitAndPartitionedParentTableGuard() {
        String longName = IndexDdlAdvisor.buildBoundedIndexName(
                "very_long_financial_settlement_ledger_entries_archive",
                List.of("organization_tenant_identifier", "settlement_created_timestamp", "account_currency_code"),
                true);
        assertThat(longName.length()).isLessThanOrEqualTo(63);

        TableMetadata partitionedEvents = new TableMetadata(
                "public",
                "events",
                Map.of(
                        "tenant_id", new ColumnMetadata("tenant_id", "bigint", false),
                        "created_at", new ColumnMetadata("created_at", "timestamp", false)),
                List.of("tenant_id", "created_at"),
                List.of(),
                TableStatsMetadata.UNKNOWN, List.of(), List.of(), Map.of(), true);

        StatementInfo stmt = parser.parse(
                "SELECT created_at FROM events WHERE tenant_id = ? ORDER BY created_at DESC").statements().get(0);
        Optional<String> ddl = IndexDdlAdvisor.suggestEsrIndex("events", stmt, partitionedEvents, "postgresql");
        assertThat(ddl).isPresent();
        assertThat(ddl.get())
                .startsWith("CREATE INDEX ")
                .doesNotContain("CREATE INDEX CONCURRENTLY idx_events")
                .contains("ON ONLY events")
                .contains("ATTACH PARTITION");
    }

    @Test
    void analyzerEmitsDiskSpillRiskCoveringOpportunityAndEnrichedSeqScanDdl() {
        TableMetadata orders = new TableMetadata(
                "public",
                "orders",
                Map.of(
                        "id", new ColumnMetadata("id", "bigint", false, Map.of(), 8, Map.of()),
                        "tenant_id", new ColumnMetadata("tenant_id", "bigint", false, Map.of(), 8, Map.of()),
                        "status", new ColumnMetadata("status", "varchar(32)", false, Map.of(), 12, Map.of()),
                        "total_cents", new ColumnMetadata("total_cents", "bigint", false, Map.of(), 8, Map.of()),
                        "notes", new ColumnMetadata("notes", "text", true, Map.of(), 600, Map.of())),
                List.of("id", "tenant_id", "status", "total_cents", "notes"),
                List.of(new IndexMetadata("idx_orders_tenant", "btree", List.of("tenant_id"), Set.of(), false, false)),
                TableStatsMetadata.UNKNOWN, List.of(), List.of(), Map.of(), false);

        SchemaMetadata schema = (s, t) -> "orders".equalsIgnoreCase(t) ? Optional.of(orders) : Optional.empty();
        ExplainDialect pgStubDialect = new ExplainDialect() {
            @Override
            public String dialectId() {
                return "postgresql";
            }

            @Override
            public boolean matches(String name) {
                return true;
            }

            @Override
            public ExplainOutcome explain(java.sql.Connection c, String sql, int timeout) {
                return ExplainOutcome.unsupported();
            }
        };

        try (AsyncExplainAnalyzer analyzer = new AsyncExplainAnalyzer(
                stubDataSource(), parser, null, ExplainConfig.defaults(), ExplainMetrics.NOOP,
                schema, Clock.fixed(Instant.ofEpochSecond(1_700_000_000L), ZoneId.of("UTC")),
                null, pgStubDialect)) {

            // 1. Sort node exceeding 80% of 4MB work_mem (50,000 rows * 100B = 5.0 MB > 3.2 MB)
            PlanNode seqScan = new PlanNode("Seq Scan", "orders", 50_000.0, 1200.0, List.of(),
                    0.0, 100, null, null, null, null, List.of());
            PlanNode sortNode = new PlanNode("Sort", null, 50_000.0, 4500.0, List.of(seqScan),
                    4200.0, 100, null, null, null, null, List.of("orders.status"));

            SqlStatementInfo info = parser.parse(
                    "SELECT id, status FROM orders WHERE tenant_id = ? AND status = ? ORDER BY total_cents DESC");
            List<Finding> findings = analyzer.analyzePlan(sortNode, info, "fp-spill", 4L * 1024L * 1024L);

            assertThat(findings).anySatisfy(f -> {
                assertThat(f.ruleId()).isEqualTo(AsyncExplainAnalyzer.RULE_DISK_SPILL_RISK);
                assertThat(f.severity()).isEqualTo(Severity.WARN);
                assertThat(f.message()).contains("exceeds 80% of work_mem");
            });
            assertThat(findings).anySatisfy(f -> {
                assertThat(f.ruleId()).isEqualTo(AsyncExplainAnalyzer.RULE_ID);
                assertThat(f.suggestion()).contains("CREATE INDEX CONCURRENTLY").contains("INCLUDE (id)");
            });

            // 2. Index Scan (not Index Only Scan) missing only 1 small column (total_cents) -> OPT_COVERING_INDEX_OPPORTUNITY
            PlanNode idxScan = new PlanNode("Index Scan", "orders", 50.0, 12.0, List.of(),
                    0.1, 16, "idx_orders_tenant", null, "(tenant_id = 1)", null, List.of());
            SqlStatementInfo coverInfo = parser.parse(
                    "SELECT tenant_id, total_cents FROM orders WHERE tenant_id = ?");
            List<Finding> coverFindings = analyzer.analyzePlan(idxScan, coverInfo, "fp-cov", 4L * 1024L * 1024L);
            assertThat(coverFindings).anySatisfy(f -> {
                assertThat(f.ruleId()).isEqualTo(AsyncExplainAnalyzer.RULE_COVERING_INDEX_OPPORTUNITY);
                assertThat(f.severity()).isEqualTo(Severity.INFO);
                assertThat(f.suggestion()).contains("ON orders (tenant_id) INCLUDE (total_cents);");
            });

            // 3. Index Only Scan must NOT trigger OPT_COVERING_INDEX_OPPORTUNITY
            PlanNode idxOnly = new PlanNode("Index Only Scan", "orders", 50.0, 8.0, List.of(),
                    0.1, 16, "idx_orders_tenant", null, "(tenant_id = 1)", null, List.of());
            assertThat(analyzer.analyzePlan(idxOnly, coverInfo, "fp-only", 4L * 1024L * 1024L))
                    .noneMatch(f -> f.ruleId().equals(AsyncExplainAnalyzer.RULE_COVERING_INDEX_OPPORTUNITY));

            // 4. Index Scan projecting a TEXT (TOAST) column must NOT suggest INCLUDE
            SqlStatementInfo toastProj = parser.parse(
                    "SELECT tenant_id, notes FROM orders WHERE tenant_id = ?");
            assertThat(analyzer.analyzePlan(idxScan, toastProj, "fp-toast", 4L * 1024L * 1024L))
                    .noneMatch(f -> f.ruleId().equals(AsyncExplainAnalyzer.RULE_COVERING_INDEX_OPPORTUNITY));

            // 5. H9: Index Scan with residual heap Filter must NOT suggest covering upgrade
            PlanNode filteredIdxScan = new PlanNode("Index Scan", "orders", 50.0, 12.0, List.of(),
                    0.1, 16, "idx_orders_tenant", "(status = 'PAID')", "(tenant_id = 1)", null, List.of());
            assertThat(analyzer.analyzePlan(filteredIdxScan, coverInfo, "fp-filt", 4L * 1024L * 1024L))
                    .noneMatch(f -> f.ruleId().equals(AsyncExplainAnalyzer.RULE_COVERING_INDEX_OPPORTUNITY));

            // 6. M6: Incremental Sort must NOT trigger full-buffer disk spill, while Hash gets hash-specific advice
            PlanNode incSort = new PlanNode("Incremental Sort", null, 50_000.0, 4500.0, List.of(seqScan),
                    4200.0, 100, null, null, null, null, List.of("orders.status"));
            assertThat(analyzer.analyzePlan(incSort, info, "fp-inc", 4L * 1024L * 1024L))
                    .noneMatch(f -> f.ruleId().equals(AsyncExplainAnalyzer.RULE_DISK_SPILL_RISK));

            PlanNode hashNode = new PlanNode("Hash", null, 50_000.0, 4500.0, List.of(seqScan),
                    4200.0, 100, null, null, null, null, List.of());
            assertThat(analyzer.analyzePlan(hashNode, info, "fp-hash", 4L * 1024L * 1024L))
                    .anySatisfy(f -> {
                        assertThat(f.ruleId()).isEqualTo(AsyncExplainAnalyzer.RULE_DISK_SPILL_RISK);
                        assertThat(f.suggestion()).contains("hash-join build side");
                    });
        }

        // H9: isSafeIncludeColumn rejects wide char/bpchar/bit and quotes reserved keywords
        assertThat(IndexDdlAdvisor.isSafeIncludeColumn(new ColumnMetadata("c", "char(2000)", false, Map.of(), 200, Map.of())))
                .isFalse();
        assertThat(IndexDdlAdvisor.isSafeIncludeColumn(new ColumnMetadata("c", "bpchar(500)", false, Map.of(), 100, Map.of())))
                .isFalse();
        assertThat(IndexDdlAdvisor.isSafeIncludeColumn(new ColumnMetadata("c", "bit(5000)", false, Map.of(), 100, Map.of())))
                .isFalse();
        assertThat(IndexDdlAdvisor.isSafeIncludeColumn(new ColumnMetadata("c", "char(16)", false, Map.of(), 16, Map.of())))
                .isTrue();

        // H9: UTF-8 byte boundary enforcement on NAMEDATALEN (63 bytes)
        String utf8Name = IndexDdlAdvisor.buildBoundedIndexName(
                "đơn_hàng_khách_hàng_siêu_dài", List.of("trạng_thái", "ngày_tạo"), true);
        assertThat(utf8Name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isLessThanOrEqualTo(63);

        // H9: Reserved SQL keywords (`order`, `user`) are double-quoted in generated DDL
        SqlStatementInfo reservedStmt = parser.parse("SELECT \"user\" FROM \"order\" WHERE \"user\" = ?");
        Optional<String> reservedDdl = IndexDdlAdvisor.suggestEsrIndex(
                "order", reservedStmt.statements().get(0), null, "postgresql");
        assertThat(reservedDdl).isPresent();
        assertThat(reservedDdl.get()).contains("ON \"order\" (\"user\")");
    }

    private static DataSource stubDataSource() {
        return (DataSource) Proxy.newProxyInstance(
                IndexDdlAndDiskSpillTest.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> null);
    }
}
