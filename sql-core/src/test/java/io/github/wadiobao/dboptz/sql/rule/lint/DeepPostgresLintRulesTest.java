package io.github.wadiobao.dboptz.sql.rule.lint;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.sql.api.ParamHints;
import io.github.wadiobao.dboptz.sql.api.ParamType;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.ForeignKeyMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableStatsMetadata;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.sql.engine.Outcome;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import io.github.wadiobao.dboptz.sql.rule.RulePresets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class DeepPostgresLintRulesTest {

    private static SchemaMetadata sampleSchema() {
        TableMetadata customers = new TableMetadata(
                "public",
                "customers",
                Map.of(
                        "id", new ColumnMetadata("id", "bigint", false),
                        "phone", new ColumnMetadata("phone", "character varying(20)", false),
                        "external_uuid", new ColumnMetadata("external_uuid", "uuid", false),
                        "created_at", new ColumnMetadata("created_at", "timestamp with time zone", false),
                        "balance", new ColumnMetadata("balance", "numeric(18,2)", false)),
                List.of("id", "phone", "external_uuid", "created_at", "balance"),
                List.of(
                        new IndexMetadata("customers_pkey", "btree", List.of("id"), Set.of(), true, true),
                        new IndexMetadata("idx_customers_phone", "btree", List.of("phone"), Set.of(), false, false)),
                new TableStatsMetadata(500_000L, 500_000L, 1_000L),
                List.of(),
                List.of(new ForeignKeyMetadata(
                        "fk_orders_customer", "public", "orders", List.of("customer_id"),
                        "public", "customers", List.of("id"), false)));

        TableMetadata orders = new TableMetadata(
                "public",
                "orders",
                Map.of(
                        "id", new ColumnMetadata("id", "bigint", false),
                        "tenant_id", new ColumnMetadata("tenant_id", "bigint", false),
                        "customer_id", new ColumnMetadata("customer_id", "bigint", false),
                        "created_at", new ColumnMetadata("created_at", "timestamp with time zone", false)),
                List.of("id", "tenant_id", "customer_id", "created_at"),
                List.of(
                        new IndexMetadata("orders_pkey", "btree", List.of("id"), Set.of(), true, true),
                        new IndexMetadata("idx_orders_tenant_created", "btree",
                                List.of("tenant_id", "created_at"), Set.of(), false, false)),
                new TableStatsMetadata(250_000L, 250_000L, 500L),
                List.of(new ForeignKeyMetadata(
                        "fk_orders_customer", "public", "orders", List.of("customer_id"),
                        "public", "customers", List.of("id"), false)),
                List.of());

        Map<String, TableMetadata> tables = Map.of("customers", customers, "orders", orders);
        return (schema, table) -> Optional.ofNullable(tables.get(table.toLowerCase()));
    }

    private static RuleEngine engine(SchemaMetadata schema) {
        return new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(RulePresets.allRecommended()),
                new ModeResolver(Mode.SUGGEST, Map.of()),
                Clock.systemUTC(),
                false,
                schema);
    }

    @Test
    void implicitTypeCastDetectsIndexBreakingMismatchesAndAllowsSafePromotions() {
        RuleEngine engine = engine(sampleSchema());

        // varchar column compared with INTEGER bound param -> warns
        ParamHints intParam = new ParamHints(Set.of(), Map.of(1, 84901234567L), Map.of(1, ParamType.INTEGER));
        Outcome badPhone = engine.evaluate("SELECT id FROM customers WHERE phone = ? LIMIT 1", intParam);
        assertThat(badPhone.findings()).extracting(Finding::ruleId).contains("LINT_IMPLICIT_TYPE_CAST");
        assertThat(badPhone.findings().get(0).message()).contains("indexed");

        // uuid column compared with STRING param without cast -> warns
        ParamHints strParam = new ParamHints(Set.of(), Map.of(), Map.of(1, ParamType.STRING));
        Outcome badUuid = engine.evaluate("SELECT id FROM customers WHERE external_uuid = ? LIMIT 1", strParam);
        assertThat(badUuid.findings()).extracting(Finding::ruleId).contains("LINT_IMPLICIT_TYPE_CAST");

        // explicit PostgreSQL cast (?::uuid) -> passes cleanly
        Outcome castUuid = engine.evaluate("SELECT id FROM customers WHERE external_uuid = ?::uuid LIMIT 1", strParam);
        assertThat(castUuid.findings()).extracting(Finding::ruleId).doesNotContain("LINT_IMPLICIT_TYPE_CAST");

        // safe promotion INTEGER -> numeric -> passes cleanly
        Outcome safeNumeric = engine.evaluate("SELECT id FROM customers WHERE balance > ? LIMIT 10", intParam);
        assertThat(safeNumeric.findings()).extracting(Finding::ruleId).doesNotContain("LINT_IMPLICIT_TYPE_CAST");
    }

    @Test
    void leftmostPrefixFlagsSkippedCompositeLeadAndPassesWhenLeadPresent() {
        RuleEngine engine = engine(sampleSchema());

        Outcome skippedLead = engine.evaluate(
                "SELECT id FROM orders WHERE created_at > now() LIMIT 20");
        assertThat(skippedLead.findings()).extracting(Finding::ruleId).contains("LINT_INDEX_LEFTMOST_PREFIX");

        Outcome withLead = engine.evaluate(
                "SELECT id FROM orders WHERE tenant_id = 1 AND created_at > now() LIMIT 20");
        assertThat(withLead.findings()).extracting(Finding::ruleId).doesNotContain("LINT_INDEX_LEFTMOST_PREFIX");
    }

    @Test
    void unboundedSelectFlagsLargeTableButExemptsPkLookupAndAggregates() {
        RuleEngine engine = engine(sampleSchema());

        Outcome unbounded = engine.evaluate("SELECT id, phone FROM customers WHERE phone = '123'");
        assertThat(unbounded.findings()).extracting(Finding::ruleId).contains("LINT_UNBOUNDED_SELECT");

        // PK equality lookup returns at most 1 row -> exempt
        Outcome pkLookup = engine.evaluate("SELECT id, phone FROM customers WHERE id = 42");
        assertThat(pkLookup.findings()).extracting(Finding::ruleId).doesNotContain("LINT_UNBOUNDED_SELECT");

        // Aggregate query -> exempt
        Outcome agg = engine.evaluate("SELECT COUNT(*) FROM customers");
        assertThat(agg.findings()).extracting(Finding::ruleId).doesNotContain("LINT_UNBOUNDED_SELECT");

        // LIMIT present -> exempt
        Outcome limited = engine.evaluate("SELECT id, phone FROM customers LIMIT 50");
        assertThat(limited.findings()).extracting(Finding::ruleId).doesNotContain("LINT_UNBOUNDED_SELECT");
    }

    @Test
    void unindexedForeignKeyFlagsParentDeleteAndChildJoin() {
        RuleEngine engine = engine(sampleSchema());

        Outcome parentDelete = engine.evaluate("DELETE FROM customers WHERE id = 10");
        assertThat(parentDelete.findings()).extracting(Finding::ruleId).contains("LINT_UNINDEXED_FOREIGN_KEY");
        assertThat(parentDelete.findings().stream()
                .filter(f -> f.ruleId().equals("LINT_UNINDEXED_FOREIGN_KEY"))
                .findFirst().orElseThrow().suggestion())
                .contains("CREATE INDEX idx_orders_customer_id ON orders (customer_id)");

        Outcome joinQuery = engine.evaluate(
                "SELECT o.id FROM orders o JOIN customers c ON o.customer_id = c.id LIMIT 10");
        assertThat(joinQuery.findings()).extracting(Finding::ruleId).contains("LINT_UNINDEXED_FOREIGN_KEY");
    }

    @Test
    void largeInListAndUpgradedLargeOffsetKeysetSuggestionWork() {
        RuleEngine engine = engine(sampleSchema());

        String placeholders = IntStream.range(0, 105).mapToObj(i -> "?").collect(Collectors.joining(", "));
        Outcome largeIn = engine.evaluate("SELECT id FROM customers WHERE id IN (" + placeholders + ") LIMIT 200");
        assertThat(largeIn.findings()).extracting(Finding::ruleId).contains("LINT_LARGE_IN_LIST");

        Outcome largeOffset = engine.evaluate(
                "SELECT id, created_at FROM orders WHERE tenant_id = 1 ORDER BY created_at DESC LIMIT 20 OFFSET 5000");
        Finding offsetFinding = largeOffset.findings().stream()
                .filter(f -> f.ruleId().equals("LINT_LARGE_OFFSET"))
                .findFirst().orElseThrow();
        assertThat(offsetFinding.suggestion()).contains("WHERE (created_at, id) < (?, ?)");
    }
}
