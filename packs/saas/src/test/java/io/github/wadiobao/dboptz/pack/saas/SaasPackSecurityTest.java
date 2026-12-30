package io.github.wadiobao.dboptz.pack.saas;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzTenantContext;
import io.github.wadiobao.dboptz.sql.api.ParamHints;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.kernel.api.metadata.SemanticTagParser;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableStatsMetadata;
import io.github.wadiobao.dboptz.sql.api.pack.RulePack;
import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import io.github.wadiobao.dboptz.sql.api.pack.RulePackLoader;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.sql.engine.Outcome;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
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

        // Hibernate-style LEFT JOIN propagates tenant isolation left -> right when left side is bound
        assertThat(eng.evaluate(
                "SELECT o.id, i.id FROM orders o LEFT JOIN invoices i "
                        + "ON o.id = i.order_id AND o.tenant_id = i.tenant_id "
                        + "WHERE o.tenant_id = ?").allowed()).isTrue();

        // Chained LEFT JOINs propagate left -> right safely
        assertThat(eng.evaluate(
                "SELECT o.id, i1.id, i2.id FROM orders o "
                        + "LEFT JOIN invoices i1 ON o.id = i1.order_id AND i1.tenant_id = o.tenant_id "
                        + "LEFT JOIN invoices i2 ON i1.id = i2.parent_id AND i2.tenant_id = i1.tenant_id "
                        + "WHERE o.tenant_id = ?").allowed()).isTrue();

        // LEFT JOIN with bound ON on right table is allowed ONLY when left table is ALSO bound in WHERE
        assertThat(eng.evaluate(
                "SELECT o.id, i.id FROM orders o LEFT JOIN invoices i "
                        + "ON o.id = i.order_id AND i.tenant_id = ? "
                        + "WHERE o.tenant_id = ?").allowed()).isTrue();

        // Red-team: LEFT JOIN MUST NEVER propagate backward (right -> left)
        assertThat(eng.evaluate(
                "SELECT o.id, i.id FROM orders o LEFT JOIN invoices i "
                        + "ON o.id = i.order_id AND i.tenant_id = ?").allowed()).isFalse();
        assertThat(eng.evaluate(
                "SELECT o.id, i.id FROM orders o LEFT JOIN invoices i "
                        + "ON o.id = i.order_id AND o.tenant_id = i.tenant_id").allowed()).isFalse();

        // Red-team: LEFT JOIN with OR in ON clause fails closed
        assertThat(eng.evaluate(
                "SELECT o.id, i.id FROM orders o LEFT JOIN invoices i "
                        + "ON (o.id = i.order_id AND o.tenant_id = i.tenant_id) OR i.status = 'PUBLIC' "
                        + "WHERE o.tenant_id = ?").allowed()).isFalse();

        // Red-team: LEFT JOIN missing tenant condition on right table fails closed
        assertThat(eng.evaluate(
                "SELECT o.id, i.id FROM orders o LEFT JOIN invoices i "
                        + "ON o.id = i.order_id WHERE o.tenant_id = ?").allowed()).isFalse();

        // Red-team: RIGHT JOIN and FULL OUTER JOIN remain strictly fail-closed
        assertThat(eng.evaluate(
                "SELECT o.id, i.id FROM orders o RIGHT JOIN invoices i "
                        + "ON o.id = i.order_id AND o.tenant_id = i.tenant_id "
                        + "WHERE o.tenant_id = ?").allowed()).isFalse();
        assertThat(eng.evaluate(
                "SELECT o.id, i.id FROM orders o FULL OUTER JOIN invoices i "
                        + "ON o.id = i.order_id AND o.tenant_id = i.tenant_id "
                        + "WHERE o.tenant_id = ?").allowed()).isFalse();
    }

    @Test
    void phase1BlocksTenantHijackUpdateEnforcesMultiTableDmlAndStrictSingleTenantIn() {
        TenantIsolationRule defaultRule = new TenantIsolationRule(
                "tenant_id", List.of("orders", "invoices"), List.of("plans"), false, false);
        RuleEngine defaultEng = engine(SchemaMetadata.EMPTY, defaultRule);

        // 1. Cross-tenant row hijacking via UPDATE ... SET tenant_id = ? is BLOCKED by default
        Outcome hijack = defaultEng.evaluate(
                "UPDATE orders SET tenant_id = ?, status = 'PAID' WHERE id = ? AND tenant_id = ?");
        assertThat(hijack.allowed()).isFalse();
        assertThat(hijack.violation().getMessage()).contains("cannot reassign discriminator column");

        // Regular UPDATE without touching tenant_id in SET remains allowed
        assertThat(defaultEng.evaluate(
                "UPDATE orders SET status = 'PAID' WHERE id = ? AND tenant_id = ?").allowed()).isTrue();

        // Opt-out forbidTenantColumnUpdate=false allows administrative tenant reassignment
        TenantIsolationRule allowReassign = new TenantIsolationRule(
                "tenant_id", List.of("orders"), List.of(), false, false, false, true);
        assertThat(engine(SchemaMetadata.EMPTY, allowReassign)
                .evaluate("UPDATE orders SET tenant_id = ? WHERE id = ? AND tenant_id = ?").allowed()).isTrue();

        // 2. Multi-table UPDATE ... FROM and DELETE ... USING require isolation on auxiliary tenant tables
        assertThat(defaultEng.evaluate(
                "UPDATE orders o SET status = 'PAID' FROM invoices i "
                        + "WHERE o.id = i.order_id AND o.tenant_id = ?").allowed()).isFalse();
        assertThat(defaultEng.evaluate(
                "UPDATE orders o SET status = 'PAID' FROM invoices i "
                        + "WHERE o.id = i.order_id AND o.tenant_id = ? AND i.tenant_id = o.tenant_id")
                .allowed()).isTrue();
        assertThat(defaultEng.evaluate(
                "DELETE FROM orders o USING invoices i WHERE o.id = i.order_id AND o.tenant_id = ?")
                .allowed()).isFalse();
        assertThat(defaultEng.evaluate(
                "DELETE FROM orders o USING invoices i "
                        + "WHERE o.id = i.order_id AND o.tenant_id = ? AND i.tenant_id = o.tenant_id")
                .allowed()).isTrue();

        // 3. Multi-value IN / PostgreSQL = ANY(?) allowed by default, blocked when allow-multi-tenant-in=false
        assertThat(defaultEng.evaluate("SELECT id FROM orders WHERE tenant_id IN (?, ?)").allowed()).isTrue();
        assertThat(defaultEng.evaluate("SELECT id FROM orders WHERE tenant_id = ANY(?)").allowed()).isTrue();
        assertThat(defaultEng.evaluate("SELECT id FROM orders WHERE tenant_id = ANY(ARRAY[1, 2])").allowed()).isTrue();
        // Subquery inside ANY(...) must ALWAYS be blocked
        assertThat(defaultEng.evaluate("SELECT id FROM orders WHERE tenant_id = ANY(SELECT id FROM plans)")
                .allowed()).isFalse();

        TenantIsolationRule strictSingleTenant = new TenantIsolationRule(
                "tenant_id", List.of("orders", "invoices"), List.of(), false, false, true, false);
        RuleEngine strictEng = engine(SchemaMetadata.EMPTY, strictSingleTenant);

        assertThat(strictEng.evaluate("SELECT id FROM orders WHERE tenant_id = ?").allowed()).isTrue();
        assertThat(strictEng.evaluate("SELECT id FROM orders WHERE tenant_id IN (?)").allowed()).isTrue();
        assertThat(strictEng.evaluate("SELECT id FROM orders WHERE tenant_id IN (?, ?)").allowed()).isFalse();
        assertThat(strictEng.evaluate("SELECT id FROM orders WHERE tenant_id = ANY(?)").allowed()).isFalse();
        // Propagated multi-value constraint across JOIN is also blocked in strict single-tenant mode
        assertThat(strictEng.evaluate(
                "SELECT o.id, i.id FROM orders o JOIN invoices i ON o.tenant_id = i.tenant_id "
                        + "WHERE o.tenant_id IN (1, 2)").allowed()).isFalse();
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

        // SEC-H6: INSERT into unknown table fails closed under failClosedOnUnknownTable=true
        Outcome unknownInsert = eng.evaluate("INSERT INTO mystery_table (id, tenant_id) VALUES (1, 1)");
        assertThat(unknownInsert.allowed()).isFalse();
        assertThat(unknownInsert.violation().getRuleId()).isEqualTo("GUARD_TENANT_INSERT_REQUIRED");

        // L-1 + Sec P2 #24: INSERT binding NULL, COALESCE(NULL, NULL), or DEFAULT to tenant column is blocked
        Outcome nullTenantInsert = eng.evaluate("INSERT INTO documents (id, org_id) VALUES (1, NULL)");
        assertThat(nullTenantInsert.allowed()).isFalse();
        assertThat(nullTenantInsert.violation().getRuleId()).isEqualTo("GUARD_TENANT_INSERT_REQUIRED");

        Outcome coalesceNullInsert = eng.evaluate(
                "INSERT INTO documents (id, org_id) VALUES (1, COALESCE(NULL, NULL))");
        assertThat(coalesceNullInsert.allowed()).isFalse();
        assertThat(coalesceNullInsert.violation().getRuleId()).isEqualTo("GUARD_TENANT_INSERT_REQUIRED");

        Outcome defaultTenantInsert = eng.evaluate(
                "INSERT INTO documents (id, org_id) VALUES (1, DEFAULT)");
        assertThat(defaultTenantInsert.allowed()).isFalse();
        assertThat(defaultTenantInsert.violation().getRuleId()).isEqualTo("GUARD_TENANT_INSERT_REQUIRED");
    }

    @Test
    void redTeamBypassesAllBlockedFailClosed() {
        TenantIsolationRule isolation = new TenantIsolationRule(
                "tenant_id", List.of("public.orders", "invoices"), List.of("plans"), false, false);
        RuleEngine eng = engine(SchemaMetadata.EMPTY, isolation, new TenantInsertRequiredRule(isolation));

        // SEC-H1: Schema-qualified config "public.orders" catches unqualified queries
        assertThat(eng.evaluate("SELECT id FROM orders").allowed()).isFalse();

        // SEC-C3: Scoped cteNames & DML target shadowing
        assertThat(eng.evaluate("WITH orders AS (SELECT 1) DELETE FROM orders").allowed()).isFalse();
        assertThat(eng.evaluate("WITH orders AS (SELECT 1) UPDATE orders SET amount = 0").allowed()).isFalse();
        assertThat(eng.evaluate(
                "SELECT (WITH orders AS (SELECT 1) SELECT 1 FROM orders), id FROM orders").allowed()).isFalse();

        // SEC-C4: PostgreSQL TABLE <tbl> statement (standalone and inside UNION)
        assertThat(eng.evaluate("TABLE orders").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT 1 UNION ALL TABLE orders").allowed()).isFalse();

        // SEC-C5: Non-bound / subquery / tautology equalities
        assertThat(eng.evaluate(
                "SELECT id FROM orders WHERE tenant_id IN (SELECT id FROM plans)").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT id FROM orders WHERE tenant_id = (tenant_id)").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT id FROM orders WHERE orders.tenant_id = tenant_id").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT id FROM orders WHERE tenant_id = tenant_id + 0").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT id FROM orders WHERE tenant_id = id").allowed()).isFalse();
        assertThat(eng.evaluate(
                "SELECT o.id FROM orders o JOIN invoices i ON o.id = i.order_id WHERE o.tenant_id = i.tenant_id")
                .allowed()).isFalse();

        // SEC-C6: Self-join, correlated outer alias, and cross-schema same-name join
        assertThat(eng.evaluate(
                "SELECT o2.id FROM orders o1 JOIN orders o2 ON o1.id <> o2.id WHERE o1.tenant_id = ?")
                .allowed()).isFalse();
        assertThat(eng.evaluate(
                "SELECT o2.id FROM orders o1 JOIN orders o2 ON o1.tenant_id = o2.tenant_id WHERE o1.tenant_id = ?")
                .allowed()).isTrue();
        assertThat(eng.evaluate(
                "SELECT o.id FROM orders o WHERE o.tenant_id = ? "
                        + "AND EXISTS (SELECT 1 FROM orders o2 WHERE o.tenant_id = ?)")
                .allowed()).isFalse();
        assertThat(eng.evaluate(
                "SELECT * FROM public.orders JOIN schema_b.orders "
                        + "ON public.orders.id = schema_b.orders.id WHERE schema_b.orders.tenant_id = ?")
                .allowed()).isFalse();

        RuleEngine bareTenantEng = engine(SchemaMetadata.EMPTY,
                new TenantIsolationRule("tenant_id", List.of("orders"), List.of(), false, false));
        assertThat(bareTenantEng.evaluate(
                "SELECT * FROM schema_a.orders JOIN schema_b.orders "
                        + "ON schema_a.orders.id = schema_b.orders.id WHERE schema_a.orders.tenant_id = ?")
                .allowed()).isFalse();

        // SEC-C7: TRUNCATE, MERGE, and INSERT ... ON CONFLICT DO UPDATE
        assertThat(eng.evaluate("TRUNCATE TABLE orders").allowed()).isFalse();
        assertThat(eng.evaluate(
                "MERGE INTO orders o USING plans p ON o.id = p.id WHEN MATCHED THEN DELETE").allowed()).isFalse();
        assertThat(eng.evaluate(
                "INSERT INTO orders (id, tenant_id, amount) VALUES (42, 1, 0) "
                        + "ON CONFLICT (id) DO UPDATE SET amount = 0").allowed()).isFalse();

        // M-2: Tag-only SaaS pack config activates without explicit enabled=true
        SaasRulePack pack = new SaasRulePack();
        assertThat(pack.createRules(new RulePackConfig(Map.of("tenant-column", "org_id")))).hasSize(2);

        // M-4: Co-occurring @sqloptz:tenant-scoped and @sqloptz:global fails closed (tenant-scoped wins)
        TableMetadata conflicting = new TableMetadata(
                "public", "mixed_tags",
                Map.of("id", new ColumnMetadata("id", "bigint", false)),
                List.of("id"), List.of(), TableStatsMetadata.UNKNOWN, List.of(), List.of(),
                SemanticTagParser.parse("@sqloptz:global @sqloptz:tenant-scoped(org_id)"));
        RuleEngine tagEng = engine(
                (s, t) -> "mixed_tags".equalsIgnoreCase(t) ? Optional.of(conflicting) : Optional.empty(),
                new TenantIsolationRule("tenant_id", List.of(), List.of(), false, false));
        assertThat(tagEng.evaluate("SELECT id FROM mixed_tags").allowed()).isFalse();
        assertThat(tagEng.evaluate("SELECT id FROM mixed_tags WHERE org_id = ?").allowed()).isTrue();
    }

    @Test
    void waveBRedTeamBlocksWritableCteMaskingCopyMultiDropAndThreePartNames() {
        TenantIsolationRule isolation = new TenantIsolationRule(
                "tenant_id", List.of("public.orders", "invoices"), List.of("public.plans"), false, false);
        TenantInsertRequiredRule insertRequired = new TenantInsertRequiredRule(isolation);
        RuleEngine eng = engine(SchemaMetadata.EMPTY, isolation, insertRequired);
        RuleEngine insertOnlyEng = engine(SchemaMetadata.EMPTY, insertRequired);

        // Security P0 #5: Sibling tenant-scoped writable CTE must NEVER mask ON CONFLICT DO UPDATE / MERGE
        assertThat(eng.evaluate(
                "WITH ok AS (UPDATE orders SET status = 'x' WHERE id = 0 AND tenant_id = ?) "
                        + "INSERT INTO orders (id, tenant_id, status) VALUES (42, 999, 'pwned') "
                        + "ON CONFLICT (id) DO UPDATE SET status = 'pwned', tenant_id = 1").allowed())
                .isFalse();
        assertThat(eng.evaluate(
                "WITH ok AS (DELETE FROM orders WHERE id = 0 AND tenant_id = ?) "
                        + "MERGE INTO orders o USING plans p ON o.id = p.id WHEN MATCHED THEN DELETE").allowed())
                .isFalse();

        // Security P0 #6: PostgreSQL COPY TO / COPY FROM blocked fail-closed across both SaaS rules
        assertThat(eng.evaluate("COPY orders TO STDOUT").allowed()).isFalse();
        assertThat(eng.evaluate("COPY orders TO '/tmp/x'").allowed()).isFalse();
        assertThat(eng.evaluate("COPY (SELECT id FROM orders) TO STDOUT").allowed()).isFalse();
        assertThat(eng.evaluate("COPY orders FROM STDIN").allowed()).isFalse();
        assertThat(eng.evaluate("COPY orders (id, tenant_id) FROM STDIN").allowed()).isFalse();
        assertThat(insertOnlyEng.evaluate("COPY orders FROM STDIN").allowed()).isFalse();
        assertThat(insertOnlyEng.evaluate("COPY orders (id, tenant_id) FROM STDIN").allowed()).isFalse();
        // Exempt table COPY TO remains allowed when no tenant table is touched
        assertThat(eng.evaluate("COPY plans TO STDOUT").allowed()).isTrue();

        // Security P0 #7: Multi-table DROP TABLE blocks when any listed table is tenant-scoped
        assertThat(eng.evaluate("DROP TABLE plans, orders").allowed()).isFalse();
        assertThat(eng.evaluate("DROP TABLE plans, public.orders").allowed()).isFalse();

        // Security P1 #16: 3-part catalog.schema.table matches 2-part schema.table config
        assertThat(eng.evaluate("SELECT id FROM mydb.public.orders").allowed()).isFalse();
        assertThat(eng.evaluate("DELETE FROM mydb.public.orders WHERE id = 1").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT id FROM mydb.public.orders WHERE tenant_id = ?").allowed()).isTrue();

        TenantIsolationRule enforceAll = new TenantIsolationRule(
                "tenant_id", List.of(), List.of("public.plans"), true, false);
        RuleEngine enforceAllEng = engine(SchemaMetadata.EMPTY, enforceAll);
        assertThat(enforceAllEng.evaluate("SELECT id FROM mydb.public.plans").allowed()).isTrue();
        assertThat(enforceAllEng.evaluate("SELECT id FROM mydb.public.orders").allowed()).isFalse();
    }

    @Test
    void runtimeOptzTenantContextBlocksCrossTenantIdorLiteralsParamsJoinsAndMultiRowInserts() {
        TenantIsolationRule isolation = new TenantIsolationRule(
                "tenant_id", List.of("orders", "invoices"), List.of("plans"), false, false);
        TenantInsertRequiredRule insertRequired = new TenantInsertRequiredRule(isolation);
        RuleEngine eng = engine(SchemaMetadata.EMPTY, isolation, insertRequired);

        // When OptzTenantContext is inactive and require-tenant-context=false, AST-only mode works as before.
        assertThat(eng.evaluate("SELECT id FROM orders WHERE tenant_id = 2").allowed()).isTrue();

        try (OptzTenantContext.Scope ignored = OptzTenantContext.open(1L)) {
            // Matching scalar literal -> allowed
            assertThat(eng.evaluate("SELECT id FROM orders WHERE tenant_id = 1").allowed()).isTrue();
            assertThat(eng.evaluate(
                    "SELECT o.id, i.id FROM orders o LEFT JOIN invoices i "
                            + "ON o.id = i.order_id AND o.tenant_id = i.tenant_id WHERE o.tenant_id = 1").allowed())
                    .isTrue();

            // Cross-tenant literal IDOR -> blocked!
            assertThat(eng.evaluate("SELECT id FROM orders WHERE tenant_id = 2").allowed()).isFalse();
            assertThat(eng.evaluate("SELECT id FROM orders WHERE tenant_id IN (1, 2)").allowed()).isFalse();
            assertThat(eng.evaluate("SELECT id FROM orders WHERE tenant_id = ANY(ARRAY[1, 2])").allowed()).isFalse();
            assertThat(eng.evaluate("UPDATE orders SET status = 'X' WHERE id = 9 AND tenant_id = 2").allowed())
                    .isFalse();
            assertThat(eng.evaluate("DELETE FROM orders WHERE id = 9 AND tenant_id = 2").allowed()).isFalse();
            assertThat(eng.evaluate(
                    "SELECT o.id, i.id FROM orders o JOIN invoices i "
                            + "ON o.id = i.order_id AND o.tenant_id = i.tenant_id WHERE o.tenant_id = 2").allowed())
                    .isFalse();

            // Parameterised queries verified via literal-free ParamHints
            ParamHints matched1 = new ParamHints(java.util.Set.of(), Map.of(), Map.of(),
                    java.util.Set.of(1), java.util.Set.of());
            ParamHints mismatched1 = new ParamHints(java.util.Set.of(), Map.of(), Map.of(),
                    java.util.Set.of(), java.util.Set.of(1));
            assertThat(eng.evaluate("SELECT id FROM orders WHERE tenant_id = ?", matched1).allowed()).isTrue();
            assertThat(eng.evaluate("SELECT id FROM orders WHERE tenant_id = ?", mismatched1).allowed()).isFalse();
            // Unverified/unbound parameter fails closed when OptzTenantContext is active
            assertThat(eng.evaluate("SELECT id FROM orders WHERE tenant_id = ?", ParamHints.EMPTY).allowed()).isFalse();
            // Named parameter (:tenantId) cannot be verified via positional JDBC hints -> fail closed
            assertThat(eng.evaluate("SELECT id FROM orders WHERE tenant_id = :tenantId", matched1).allowed()).isFalse();

            // INSERT anti-IDOR: single-row & multi-row VALUES
            assertThat(eng.evaluate("INSERT INTO orders (id, tenant_id) VALUES (10, 1)").allowed()).isTrue();
            assertThat(eng.evaluate("INSERT INTO orders (id, tenant_id) VALUES (10, 2)").allowed()).isFalse();
            assertThat(eng.evaluate("INSERT INTO orders (id, tenant_id) VALUES (10, 1), (11, 2)").allowed()).isFalse();

            ParamHints matched2 = new ParamHints(java.util.Set.of(), Map.of(), Map.of(),
                    java.util.Set.of(2), java.util.Set.of());
            ParamHints mismatched2 = new ParamHints(java.util.Set.of(), Map.of(), Map.of(),
                    java.util.Set.of(), java.util.Set.of(2));
            assertThat(eng.evaluate("INSERT INTO orders (id, tenant_id) VALUES (?, ?)", matched2).allowed()).isTrue();
            assertThat(eng.evaluate("INSERT INTO orders (id, tenant_id) VALUES (?, ?)", mismatched2).allowed())
                    .isFalse();

            // Global/exempt table stays unaffected
            assertThat(eng.evaluate("SELECT id FROM plans").allowed()).isTrue();
        }

        // Strict require-tenant-context=true blocks when OptzTenantContext is not bound
        List<SqlRule> strictRules = new SaasRulePack().createRules(new io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig(Map.of(
                "enabled", true,
                "tenant-tables", List.of("orders"),
                "require-tenant-context", true)));
        RuleEngine strictEng = engine(SchemaMetadata.EMPTY, strictRules.toArray(SqlRule[]::new));
        assertThat(strictEng.evaluate("SELECT id FROM orders WHERE tenant_id = 1").allowed()).isFalse();
        assertThat(strictEng.evaluate("INSERT INTO orders (id, tenant_id) VALUES (1, 1)").allowed()).isFalse();
        try (OptzTenantContext.Scope ignored = OptzTenantContext.open(1L)) {
            assertThat(strictEng.evaluate("SELECT id FROM orders WHERE tenant_id = 1").allowed()).isTrue();
            assertThat(strictEng.evaluate("INSERT INTO orders (id, tenant_id) VALUES (1, 1)").allowed()).isTrue();
        }
    }
}
