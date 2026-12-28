package io.github.wadiobao.sqloptz.pack.saas;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.sqloptz.api.Mode;
import io.github.wadiobao.sqloptz.api.SqlRule;
import io.github.wadiobao.sqloptz.api.metadata.ColumnMetadata;
import io.github.wadiobao.sqloptz.api.metadata.SchemaMetadata;
import io.github.wadiobao.sqloptz.api.metadata.SemanticTagParser;
import io.github.wadiobao.sqloptz.api.metadata.TableMetadata;
import io.github.wadiobao.sqloptz.api.metadata.TableStatsMetadata;
import io.github.wadiobao.sqloptz.api.pack.RulePack;
import io.github.wadiobao.sqloptz.api.pack.RulePackConfig;
import io.github.wadiobao.sqloptz.api.pack.RulePackLoader;
import io.github.wadiobao.sqloptz.api.parse.ParserConfig;
import io.github.wadiobao.sqloptz.engine.CachingSqlParser;
import io.github.wadiobao.sqloptz.engine.ModeResolver;
import io.github.wadiobao.sqloptz.engine.Outcome;
import io.github.wadiobao.sqloptz.engine.RuleEngine;
import io.github.wadiobao.sqloptz.engine.RuleRegistry;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class SaasPackSecurityTest {

    private static RuleEngine engine(SchemaMetadata schema, SqlRule... rules) {
        return new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of(rules)),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false,
                schema);
    }

    @Test
    void serviceLoaderDiscoversSaasPackAndWiresRules() {
        assertThat(RulePackLoader.discover()).extracting(RulePack::id).contains("saas");

        SaasRulePack pack = new SaasRulePack();
        List<SqlRule> rules = pack.createRules(new RulePackConfig(Map.of(
                "enabled", true,
                "tenant-column", "tenant_id",
                "tenant-tables", List.of("orders", "invoices"))));
        assertThat(rules).extracting(SqlRule::id)
                .containsExactly("GUARD_TENANT_ISOLATION", "GUARD_TENANT_INSERT_REQUIRED");
    }

    @Test
    void blocksMissingTenantPredicateOrBypassCteBypassSubqueryBypassAndSelfComparison() {
        TenantIsolationRule rule = new TenantIsolationRule(
                "tenant_id", List.of("orders", "invoices"), List.of("plans"), false, false);
        RuleEngine eng = engine(SchemaMetadata.EMPTY, rule, new TenantInsertRequiredRule(rule));

        // Valid isolated queries
        assertThat(eng.evaluate("SELECT id FROM orders WHERE tenant_id = ? AND status = 'PAID'").allowed()).isTrue();
        assertThat(eng.evaluate("UPDATE orders SET status = 'DONE' WHERE id = ? AND tenant_id = ?").allowed()).isTrue();
        assertThat(eng.evaluate("DELETE FROM orders WHERE id = ? AND tenant_id = ?").allowed()).isTrue();
        assertThat(eng.evaluate("SELECT id FROM plans").allowed()).isTrue(); // exempt global table

        // Missing tenant_id
        assertThat(eng.evaluate("SELECT id FROM orders WHERE status = 'PAID'").allowed()).isFalse();
        assertThat(eng.evaluate("UPDATE orders SET status = 'DONE' WHERE id = ?").allowed()).isFalse();
        assertThat(eng.evaluate("DELETE FROM orders WHERE id = ?").allowed()).isFalse();

        // Red-team: OR bypass
        assertThat(eng.evaluate("SELECT id FROM orders WHERE tenant_id = ? OR status = 'PUBLIC'").allowed()).isFalse();

        // Red-team: Self-comparison tautology
        assertThat(eng.evaluate("SELECT id FROM orders WHERE tenant_id = tenant_id").allowed()).isFalse();

        // Red-team: Unconstrained inner CTE masked by outer filter
        assertThat(eng.evaluate(
                "WITH all_inv AS (SELECT id, tenant_id FROM invoices) SELECT id FROM all_inv WHERE tenant_id = ?")
                .allowed()).isFalse();

        // Red-team: Unconstrained subquery inside constrained outer query
        assertThat(eng.evaluate(
                "SELECT id FROM orders WHERE tenant_id = ? AND id IN (SELECT order_id FROM invoices)")
                .allowed()).isFalse();

        // Valid CTE + subquery where EVERY scope constrains tenant_id
        assertThat(eng.evaluate(
                "WITH scoped_inv AS (SELECT order_id FROM invoices WHERE tenant_id = ?) "
                        + "SELECT id FROM orders WHERE tenant_id = ? AND id IN (SELECT order_id FROM scoped_inv)")
                .allowed()).isTrue();
    }

    @Test
    void multiTableInnerJoinPropagatesTenantConstraintWhileLeftJoinAndUnlinkedJoinFailClosed() {
        TenantIsolationRule rule = new TenantIsolationRule(
                "tenant_id", List.of("orders", "invoices"), List.of(), false, false);
        RuleEngine eng = engine(SchemaMetadata.EMPTY, rule);

        // INNER JOIN linking o.tenant_id = i.tenant_id with o.tenant_id = ? constrains both tables
        assertThat(eng.evaluate(
                "SELECT o.id, i.id FROM orders o JOIN invoices i "
                        + "ON o.id = i.order_id AND o.tenant_id = i.tenant_id "
                        + "WHERE o.tenant_id = ?").allowed()).isTrue();

        // INNER JOIN missing tenant_id link -> invoices is unconstrained -> BLOCKED
        assertThat(eng.evaluate(
                "SELECT o.id, i.id FROM orders o JOIN invoices i ON o.id = i.order_id WHERE o.tenant_id = ?")
                .allowed()).isFalse();

        // LEFT JOIN cannot rely on ON equality to guarantee isolation of right table -> BLOCKED
        assertThat(eng.evaluate(
                "SELECT o.id, i.id FROM orders o LEFT JOIN invoices i "
                        + "ON o.id = i.order_id AND o.tenant_id = i.tenant_id "
                        + "WHERE o.tenant_id = ?").allowed()).isFalse();
    }

    @Test
    void enforcesExplicitTenantColumnOnInsertAndHonorsSemanticTags() {
        TableMetadata orgDocs = new TableMetadata(
                "public", "documents",
                Map.of("id", new ColumnMetadata("id", "bigint", false),
                        "org_id", new ColumnMetadata("org_id", "uuid", false)),
                List.of("id", "org_id"), List.of(), TableStatsMetadata.UNKNOWN, List.of(), List.of(),
                SemanticTagParser.parse("Tenant docs @sqloptz:tenant-scoped(org_id)"));
        TableMetadata currencies = new TableMetadata(
                "public", "currencies",
                Map.of("code", new ColumnMetadata("code", "text", false)),
                List.of("code"), List.of(), TableStatsMetadata.UNKNOWN, List.of(), List.of(),
                SemanticTagParser.parse("Lookup @sqloptz:global"));
        SchemaMetadata schema = (s, t) -> switch (t.toLowerCase()) {
            case "documents" -> Optional.of(orgDocs);
            case "currencies" -> Optional.of(currencies);
            default -> Optional.empty();
        };

        TenantIsolationRule isolation = new TenantIsolationRule(
                "tenant_id", List.of(), List.of(), false, true);
        RuleEngine eng = engine(schema, isolation, new TenantInsertRequiredRule(isolation));

        // @sqloptz:tenant-scoped(org_id) requires org_id (not default tenant_id)
        assertThat(eng.evaluate("SELECT id FROM documents WHERE org_id = ?").allowed()).isTrue();
        assertThat(eng.evaluate("SELECT id FROM documents WHERE tenant_id = ?").allowed()).isFalse();

        // @sqloptz:global exempts lookup table even under failClosedOnUnknownTable
        assertThat(eng.evaluate("SELECT code FROM currencies").allowed()).isTrue();

        // Uncached unknown table blocked under failClosedOnUnknownTable=true
        Outcome unknown = eng.evaluate("SELECT id FROM mystery_table");
        assertThat(unknown.allowed()).isFalse();
        assertThat(unknown.violation().getRuleId()).isEqualTo("GUARD_TENANT_ISOLATION");

        // INSERT checks
        assertThat(eng.evaluate("INSERT INTO documents (id, org_id) VALUES (?, ?)").allowed()).isTrue();
        Outcome missingCol = eng.evaluate("INSERT INTO documents (id) VALUES (?)");
        assertThat(missingCol.allowed()).isFalse();
        assertThat(missingCol.violation().getRuleId()).isEqualTo("GUARD_TENANT_INSERT_REQUIRED");

        Outcome positionalInsert = eng.evaluate("INSERT INTO documents VALUES (?, ?)");
        assertThat(positionalInsert.allowed()).isFalse();
        assertThat(positionalInsert.violation().getRuleId()).isEqualTo("GUARD_TENANT_INSERT_REQUIRED");
    }
}
