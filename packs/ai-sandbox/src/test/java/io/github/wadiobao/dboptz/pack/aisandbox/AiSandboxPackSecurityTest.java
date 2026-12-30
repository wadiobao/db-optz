package io.github.wadiobao.dboptz.pack.aisandbox;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.metadata.SemanticTagParser;
import io.github.wadiobao.dboptz.sql.api.ParamHints;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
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
import java.util.Set;
import org.junit.jupiter.api.Test;

class AiSandboxPackSecurityTest {

    private static RuleEngine engine(SqlRule... rules) {
        return new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of(rules)),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false);
    }

    @Test
    void serviceLoaderDiscoversAiSandboxPackAndWiresBudget() {
        assertThat(RulePackLoader.discover()).extracting(RulePack::id).contains("ai-sandbox");

        AiSandboxRulePack pack = new AiSandboxRulePack();
        List<SqlRule> rules = pack.createRules(new RulePackConfig(Map.of(
                "enabled", true,
                "max-rows", 500,
                "max-joins", 3)));
        assertThat(rules).extracting(SqlRule::id)
                .containsExactly("GUARD_AI_SANDBOX", "GUARD_COMPLEXITY_BUDGET");
    }

    @Test
    void blocksWritesDangerousFunctionsSystemCatalogsRowLocksAndUnboundedOrExcessiveLimits() {
        RuleEngine eng = engine(
                new AiSandboxGuardRule(500, true, false, true),
                new ComplexityBudgetRule(2, 1, 2, true, true));

        // Valid bounded analytical SELECT
        assertThat(eng.evaluate(
                "SELECT o.status, COUNT(*) FROM orders o JOIN customers c ON c.id = o.customer_id "
                        + "GROUP BY o.status LIMIT 100").allowed()).isTrue();

        // Missing LIMIT
        Outcome noLimit = eng.evaluate("SELECT id FROM orders");
        assertThat(noLimit.allowed()).isFalse();
        assertThat(noLimit.violation().getRuleId()).isEqualTo("GUARD_AI_SANDBOX");

        // Excessive LIMIT 999999
        assertThat(eng.evaluate("SELECT id FROM orders LIMIT 999999").allowed()).isFalse();

        // Parameterized LIMIT ? blocked when allowParameterizedLimit=false
        assertThat(eng.evaluate("SELECT id FROM orders LIMIT ?").allowed()).isFalse();

        // Dangerous PostgreSQL functions
        assertThat(eng.evaluate("SELECT pg_sleep(60) LIMIT 1").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT pg_read_file('/etc/passwd') LIMIT 1").allowed()).isFalse();

        // System catalog exfiltration
        assertThat(eng.evaluate("SELECT rolname FROM pg_catalog.pg_roles LIMIT 10").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT table_name FROM information_schema.tables LIMIT 10").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT usename FROM pg_shadow LIMIT 10").allowed()).isFalse();

        // Mutations & row locks
        assertThat(eng.evaluate("DELETE FROM orders WHERE id = 1").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT id FROM orders LIMIT 10 FOR UPDATE").allowed()).isFalse();
    }

    @Test
    void blocksCartesianJoinsRecursiveCtesExcessiveJoinsDeepSubqueriesAndTooManyCtes() {
        RuleEngine eng = engine(
                AiSandboxGuardRule.defaults(),
                new ComplexityBudgetRule(2, 1, 2, true, true));

        // CROSS JOIN & comma-join Cartesian product
        Outcome cross = eng.evaluate("SELECT a.id FROM orders a CROSS JOIN users b LIMIT 10");
        assertThat(cross.allowed()).isFalse();
        assertThat(cross.violation().getRuleId()).isEqualTo("GUARD_COMPLEXITY_BUDGET");

        assertThat(eng.evaluate("SELECT a.id FROM orders a, users b LIMIT 10").allowed()).isFalse();

        // WITH RECURSIVE DoS
        assertThat(eng.evaluate(
                "WITH RECURSIVE r AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM r) SELECT n FROM r LIMIT 10")
                .allowed()).isFalse();

        // Too many JOINs (3 > maxJoins=2)
        assertThat(eng.evaluate(
                "SELECT a.id FROM a JOIN b ON b.a_id = a.id JOIN c ON c.b_id = b.id JOIN d ON d.c_id = c.id LIMIT 10")
                .allowed()).isFalse();

        // Deep nested subqueries (depth 2 > maxSubqueryDepth=1)
        assertThat(eng.evaluate(
                "SELECT id FROM a WHERE id IN (SELECT a_id FROM b WHERE b_id IN (SELECT id FROM c)) LIMIT 10")
                .allowed()).isFalse();

        // Too many CTEs (3 > maxCtes=2)
        assertThat(eng.evaluate(
                "WITH c1 AS (SELECT 1), c2 AS (SELECT 2), c3 AS (SELECT 3) SELECT * FROM c1 LIMIT 10")
                .allowed()).isFalse();

        // SEC-H3: Degenerate JOIN ON 1 = 1 / ON true Cartesian product bypass
        assertThat(eng.evaluate("SELECT a.id FROM big_a a JOIN big_b b ON 1 = 1 LIMIT 10").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT a.id FROM big_a a JOIN big_b b ON true LIMIT 10").allowed()).isFalse();
    }

    @Test
    void redTeamLimitFetchCatalogAndDosFunctionBypassesBlocked() {
        RuleEngine eng = engine(
                new AiSandboxGuardRule(500, true, false, true, true),
                ComplexityBudgetRule.defaults());

        // SEC-C1: Inner subquery LIMIT 1 cannot mask unbounded/dynamic/parameterized outer LIMIT
        assertThat(eng.evaluate("SELECT id FROM users WHERE EXISTS (SELECT 1 LIMIT 1) LIMIT ALL").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT id FROM users WHERE EXISTS (SELECT 1 LIMIT 1) LIMIT NULL").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT id FROM users WHERE EXISTS (SELECT 1 LIMIT 1) LIMIT 1000000 + 0").allowed())
                .isFalse();
        assertThat(eng.evaluate("SELECT id FROM users WHERE EXISTS (SELECT 1 LIMIT 1) LIMIT ?").allowed()).isFalse();

        // SEC-C2: FETCH FIRST ... WITH TIES and PERCENT full-table dump bypasses
        assertThat(eng.evaluate("SELECT id FROM users ORDER BY true FETCH FIRST 1 ROW WITH TIES").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT id FROM users FETCH FIRST 100 PERCENT ROWS ONLY").allowed()).isFalse();

        // SEC-H2: 3-part catalog.information_schema.* and pg_temp/pg_toast exfiltration
        assertThat(eng.evaluate("SELECT table_name FROM mydb.information_schema.tables LIMIT 10").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT * FROM pg_temp.leaked_staging LIMIT 10").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT * FROM pg_toast.pg_toast_1234 LIMIT 10").allowed()).isFalse();

        // SEC-H3: Set-returning / memory-amplifying DoS functions under LIMIT 1
        assertThat(eng.evaluate("SELECT count(*) FROM generate_series(1, 1000000000) LIMIT 1").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT repeat('a', 1000000000) LIMIT 1").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT lpad('a', 1000000000, 'a') LIMIT 1").allowed()).isFalse();

        // M-3: Legitimately bounded outer UNION LIMIT is allowed
        assertThat(eng.evaluate("SELECT id FROM orders UNION ALL SELECT id FROM invoices LIMIT 100").allowed())
                .isTrue();
    }

    @Test
    void phase2EnforcesTableAllowDenyListsPiiProtectionOffsetCapUnionBudgetAndDialectFunctions() {
        TableMetadata customers = new TableMetadata(
                "public", "customers",
                Map.of(
                        "id", new ColumnMetadata("id", "bigint", false),
                        "full_name", new ColumnMetadata("full_name", "text", false),
                        "cccd", new ColumnMetadata("cccd", "varchar", false,
                                SemanticTagParser.parse("@dboptz:pii"))),
                List.of("id", "full_name", "cccd"), List.of(), TableStatsMetadata.UNKNOWN, List.of(), List.of());
        SchemaMetadata schema = (s, t) -> "customers".equalsIgnoreCase(t) ? Optional.of(customers) : Optional.empty();

        AiSandboxRulePack pack = new AiSandboxRulePack();
        List<SqlRule> rules = pack.createRules(new RulePackConfig(Map.of(
                "enabled", true,
                "max-rows", 200,
                "max-offset", 500,
                "max-set-operations", 2,
                "allowed-tables", List.of("customers", "orders", "vw_sales"),
                "denied-tables", List.of("orders"), // denied beats allowed (fail-closed)
                "denied-columns", List.of("password_hash", "*_secret", "*_token"),
                "forbid-pii-columns", true,
                "forbid-amplifying-functions", true)));

        RuleEngine eng = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(rules),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false,
                schema);

        // Allowed table + non-PII columns + within LIMIT/OFFSET
        assertThat(eng.evaluate("SELECT id, full_name FROM customers LIMIT 50 OFFSET 100").allowed()).isTrue();
        assertThat(eng.evaluate("SELECT id FROM vw_sales LIMIT 100").allowed()).isTrue();

        // 1. Table allowlist & denylist precedence (denied beats allowed)
        assertThat(eng.evaluate("SELECT id FROM api_keys LIMIT 10").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT id FROM orders LIMIT 10").allowed()).isFalse();

        // 2. Denied column globs & @dboptz:pii protection (explicit and SELECT *)
        assertThat(eng.evaluate("SELECT id, api_secret FROM vw_sales LIMIT 10").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT id, password_hash FROM vw_sales LIMIT 10").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT id, cccd FROM customers LIMIT 10").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT * FROM customers LIMIT 10").allowed()).isFalse();

        // 3. OFFSET cap (literal and parameterised)
        assertThat(eng.evaluate("SELECT id FROM vw_sales LIMIT 10 OFFSET 50000").allowed()).isFalse();
        assertThat(eng.evaluate(
                "SELECT id FROM vw_sales LIMIT 10 OFFSET ?",
                new ParamHints(Set.of(), Map.of(1, 10_000L))).allowed()).isFalse();
        assertThat(eng.evaluate(
                "SELECT id FROM vw_sales LIMIT 10 OFFSET ?",
                new ParamHints(Set.of(), Map.of(1, 200L))).allowed()).isTrue();

        // 4. UNION / set-operation budget (2 allowed, 3 blocked)
        assertThat(eng.evaluate(
                "SELECT id FROM vw_sales UNION ALL SELECT id FROM vw_sales UNION ALL SELECT id FROM vw_sales LIMIT 10")
                .allowed()).isTrue();
        Outcome tooManyUnions = eng.evaluate(
                "SELECT id FROM vw_sales UNION ALL SELECT id FROM vw_sales "
                        + "UNION ALL SELECT id FROM vw_sales UNION ALL SELECT id FROM vw_sales LIMIT 10");
        assertThat(tooManyUnions.allowed()).isFalse();
        assertThat(tooManyUnions.violation().getRuleId()).isEqualTo("GUARD_COMPLEXITY_BUDGET");

        // 5. ReDoS / set-returning functions blocked (regexp_matches, jsonb_array_elements)
        assertThat(eng.evaluate("SELECT regexp_matches('aaaa', '(a+)+$') FROM vw_sales LIMIT 1").allowed()).isFalse();
        assertThat(eng.evaluate("SELECT jsonb_array_elements(payload) FROM vw_sales LIMIT 1").allowed()).isFalse();

        // 6. YAML forbid-amplifying-functions=false actually propagates through AiSandboxRulePack
        List<SqlRule> relaxedRules = pack.createRules(new RulePackConfig(Map.of(
                "enabled", true,
                "forbid-amplifying-functions", false)));
        RuleEngine relaxedEng = engine(relaxedRules.toArray(SqlRule[]::new));
        assertThat(relaxedEng.evaluate("SELECT repeat('a', 3) LIMIT 1").allowed()).isTrue();
    }

    @Test
    void waveBRedTeamBlocksCrossSchemaAllowlistThreePartDenylistMissingSchemaWildcardAndDynamicOffset() {
        // Security P1 #15: Strict schema-aware allowlist (no cross-schema bare-name escape)
        AiSandboxGuardRule allowCustomersOnly = new AiSandboxGuardRule(
                200, 500, true, false, true, true, true,
                List.of("customers"), List.of(), AiSandboxGuardRule.DEFAULT_DENIED_COLUMNS);
        RuleEngine customersOnlyEng = engine(allowCustomersOnly);
        assertThat(customersOnlyEng.evaluate("SELECT id FROM customers LIMIT 10").allowed()).isTrue();
        assertThat(customersOnlyEng.evaluate("SELECT id FROM admin.customers LIMIT 10").allowed()).isFalse();
        assertThat(customersOnlyEng.evaluate("SELECT id FROM mydb.admin.customers LIMIT 10").allowed()).isFalse();

        AiSandboxGuardRule allowReportingSalesOnly = new AiSandboxGuardRule(
                200, 500, true, false, true, true, true,
                List.of("reporting.sales"), List.of(), AiSandboxGuardRule.DEFAULT_DENIED_COLUMNS);
        RuleEngine reportingSalesEng = engine(allowReportingSalesOnly);
        assertThat(reportingSalesEng.evaluate("SELECT id FROM reporting.sales LIMIT 10").allowed()).isTrue();
        assertThat(reportingSalesEng.evaluate("SELECT id FROM sales LIMIT 10").allowed()).isFalse();
        assertThat(reportingSalesEng.evaluate("SELECT id FROM public.sales LIMIT 10").allowed()).isFalse();

        // Security P1 #16: 3-part catalog.schema.table matches 2-part denied-tables
        AiSandboxGuardRule denyPublicSecrets = new AiSandboxGuardRule(
                200, 500, true, false, true, true, true,
                List.of(), List.of("public.secrets"), AiSandboxGuardRule.DEFAULT_DENIED_COLUMNS);
        RuleEngine denySecretsEng = engine(denyPublicSecrets);
        assertThat(denySecretsEng.evaluate("SELECT id FROM mydb.public.secrets LIMIT 10").allowed()).isFalse();
        assertThat(denySecretsEng.evaluate("SELECT id FROM public.secrets LIMIT 10").allowed()).isFalse();
        assertThat(denySecretsEng.evaluate("SELECT id FROM secrets LIMIT 10").allowed()).isFalse();

        // Security P1 #17: SELECT * / TABLE fails closed when SchemaMetadata is missing/partial
        assertThat(customersOnlyEng.evaluate("SELECT * FROM customers LIMIT 10").allowed()).isFalse();
        assertThat(customersOnlyEng.evaluate("TABLE customers LIMIT 10").allowed()).isFalse();

        TableMetadata safeMetrics = new TableMetadata(
                "public", "safe_metrics",
                Map.of("id", new ColumnMetadata("id", "bigint", false),
                        "total", new ColumnMetadata("total", "numeric", false)),
                List.of("id", "total"), List.of(), TableStatsMetadata.UNKNOWN, List.of(), List.of());
        SchemaMetadata partialSchema = (s, t) ->
                "safe_metrics".equalsIgnoreCase(t) ? Optional.of(safeMetrics) : Optional.empty();
        RuleEngine partialSchemaEng = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of(new AiSandboxGuardRule(
                        200, 500, true, false, true, true, true,
                        List.of(), List.of(), AiSandboxGuardRule.DEFAULT_DENIED_COLUMNS))),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false,
                partialSchema);
        assertThat(partialSchemaEng.evaluate("SELECT * FROM safe_metrics LIMIT 10").allowed()).isTrue();
        assertThat(partialSchemaEng.evaluate("SELECT * FROM vw_sales LIMIT 10").allowed()).isFalse();
        assertThat(partialSchemaEng.evaluate("SELECT id FROM vw_sales LIMIT 10").allowed()).isTrue();

        // Security P1 #18: Dynamic, parenthesized, cast, named-param, and subquery OFFSET expressions blocked
        assertThat(partialSchemaEng.evaluate("SELECT id FROM vw_sales LIMIT 10 OFFSET 1000000 + 0").allowed())
                .isFalse();
        assertThat(partialSchemaEng.evaluate("SELECT id FROM vw_sales LIMIT 10 OFFSET (50000)").allowed())
                .isFalse();
        assertThat(partialSchemaEng.evaluate("SELECT id FROM vw_sales LIMIT 10 OFFSET 50000::bigint").allowed())
                .isFalse();
        assertThat(partialSchemaEng.evaluate("SELECT id FROM vw_sales LIMIT 10 OFFSET :off").allowed())
                .isFalse();
        assertThat(partialSchemaEng.evaluate("SELECT id FROM safe_metrics LIMIT 10 OFFSET (SELECT 50000)").allowed())
                .isFalse();

        // Security P2 #23: Regex ReDoS operators, NATURAL JOIN, expanded amplifying functions, & 64-fn overflow
        RuleEngine aiAndBudget = engine(AiSandboxGuardRule.defaults(), ComplexityBudgetRule.defaults());
        assertThat(aiAndBudget.evaluate("SELECT id FROM vw_sales WHERE name ~ '(a+)+$' LIMIT 10").allowed()).isFalse();
        assertThat(aiAndBudget.evaluate("SELECT id FROM vw_sales WHERE name ~* 'foo' LIMIT 10").allowed()).isFalse();
        assertThat(aiAndBudget.evaluate("SELECT id FROM vw_sales WHERE name SIMILAR TO '%(a|b)+%' LIMIT 10").allowed())
                .isFalse();
        assertThat(aiAndBudget.evaluate("SELECT substring(name FROM '(a+)+') FROM vw_sales LIMIT 10").allowed())
                .isFalse();
        assertThat(aiAndBudget.evaluate("SELECT substring(name, 1, 5) FROM vw_sales LIMIT 10").allowed()).isTrue();
        assertThat(aiAndBudget.evaluate("SELECT a.id FROM t1 a NATURAL JOIN t2 b LIMIT 10").allowed()).isFalse();
        assertThat(aiAndBudget.evaluate("SELECT jsonb_array_elements_text(payload) FROM vw_sales LIMIT 10").allowed())
                .isFalse();
        assertThat(aiAndBudget.evaluate("SELECT regexp_replace(name, 'a', 'b') FROM vw_sales LIMIT 10").allowed())
                .isFalse();
        assertThat(aiAndBudget.evaluate("SELECT array_fill(1, ARRAY[100000]) LIMIT 10").allowed()).isFalse();
        assertThat(aiAndBudget.evaluate("SELECT string_to_table('a,b', ',') LIMIT 10").allowed()).isFalse();

        // 65+ distinct functions trigger invokedFunctionsOverflow -> fail-closed in AI sandbox
        StringBuilder manyFns = new StringBuilder("SELECT ");
        for (int i = 0; i < 66; i++) {
            if (i > 0) {
                manyFns.append(", ");
            }
            manyFns.append("f").append(i).append("(1)");
        }
        manyFns.append(" FROM vw_sales LIMIT 10");
        assertThat(aiAndBudget.evaluate(manyFns.toString()).allowed()).isFalse();
    }
}
