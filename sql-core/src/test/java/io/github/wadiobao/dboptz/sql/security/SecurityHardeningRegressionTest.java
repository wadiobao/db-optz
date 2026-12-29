package io.github.wadiobao.dboptz.sql.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.OptzBypass;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableStatsMetadata;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.api.parse.SqlStatementParser;
import io.github.wadiobao.dboptz.sql.api.rewrite.RewriteOptions;
import io.github.wadiobao.dboptz.sql.api.rewrite.RewriteResult;
import io.github.wadiobao.dboptz.kernel.audit.AuditLogListener;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.sql.engine.Outcome;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
import io.github.wadiobao.dboptz.sql.rewrite.SafeSqlRewriter;
import io.github.wadiobao.dboptz.sql.rule.guard.TableColumnAllowlistRule;
import io.github.wadiobao.dboptz.sql.rule.guard.WriteWithoutWhereRule;
import io.github.wadiobao.dboptz.sql.rule.lint.UnboundedSelectRule;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Red-team security regression tests covering CTE alias shadowing, ON CONFLICT DO UPDATE ledger
 * overwrites, tautology bypasses, SafeSqlRewriter edge cases, SIEM audit guarantees, and
 * literal-free parse failure messages.
 */
class SecurityHardeningRegressionTest {

    @Test
    void cteAliasShadowingCannotBypassColumnAllowlistGuards() {
        RuleEngine engine = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of(
                        TableColumnAllowlistRule.builder().allowTable("users", "id", "name").build())),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false);

        // CTE "u" shadowed by real table alias "users AS u"
        Outcome shadowedAlias = engine.evaluate(
                "WITH u AS (SELECT 1) SELECT u.ssn, u.password_hash FROM users AS u");
        assertThat(shadowedAlias.allowed()).isFalse();

        // CTE "users" shadowed by schema-qualified "public.users"
        Outcome shadowedSchema = engine.evaluate(
                "WITH users AS (SELECT 1) SELECT users.password_hash FROM public.users");
        assertThat(shadowedSchema.allowed()).isFalse();
    }

    @Test
    void insertOnConflictDoUpdateIsRecordedInModifiedTables() {
        SqlStatementParser parser = CachingSqlParser.create(ParserConfig.defaults());

        assertThat(parser.parse("INSERT INTO ledger_entries (id, amount) VALUES (1, 100)")
                .statements().get(0).modifiedTables()).isEmpty();
        assertThat(parser.parse("INSERT INTO ledger_entries (id, amount) VALUES (1, 100) ON CONFLICT (id) DO NOTHING")
                .statements().get(0).modifiedTables()).isEmpty();

        SqlStatementInfo upsert = parser.parse(
                "INSERT INTO ledger_entries (id, amount) VALUES (1, 0) "
                        + "ON CONFLICT (id) DO UPDATE SET amount = EXCLUDED.amount");
        assertThat(upsert.statements().get(0).modifiedTables()).contains("ledger_entries");
    }

    @Test
    void extendedTautologiesAreBlockedByWriteWithoutWhere() {
        RuleEngine engine = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of(new WriteWithoutWhereRule())),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false);

        assertThat(engine.evaluate("DELETE FROM users WHERE NOT false").allowed()).isFalse();
        assertThat(engine.evaluate("DELETE FROM users WHERE 1 < 2").allowed()).isFalse();
        assertThat(engine.evaluate("UPDATE users SET a = 1 WHERE 1 IS NOT NULL").allowed()).isFalse();
        assertThat(engine.evaluate("DELETE FROM users WHERE true::boolean").allowed()).isFalse();
    }

    @Test
    void orPredicateWithPkDoesNotExemptUnboundedSelect() {
        TableMetadata big = new TableMetadata(
                "public", "users",
                Map.of("id", new ColumnMetadata("id", "bigint", false),
                        "status", new ColumnMetadata("status", "text", false)),
                List.of("id", "status"),
                List.of(new IndexMetadata("users_pkey", "btree", List.of("id"), Set.of(), true, true)),
                new TableStatsMetadata(500_000L, 500_000L, 0L),
                List.of(), List.of());
        SchemaMetadata schema = (s, t) -> "users".equalsIgnoreCase(t) ? Optional.of(big) : Optional.empty();
        RuleEngine engine = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of(new UnboundedSelectRule())),
                new ModeResolver(Mode.SUGGEST, Map.of()),
                Clock.systemUTC(),
                false,
                schema);

        Outcome orQuery = engine.evaluate("SELECT id FROM users WHERE id = 1 OR status = 'active'");
        assertThat(orQuery.findings()).extracting(Finding::ruleId).contains("LINT_UNBOUNDED_SELECT");
    }

    @Test
    void safeSqlRewriterProtectsParamsOuterJoinsQuotedCaseAndForUpdate() {
        SafeSqlRewriter rewriter = new SafeSqlRewriter();

        // 1. Subquery ORDER BY containing JDBC parameter '?' must NOT be stripped (would shift ? indexes)
        String paramOrder = "SELECT s.id FROM (SELECT id FROM orders ORDER BY CASE WHEN priority = ? THEN 0 ELSE 1 END) s WHERE s.id = ?";
        assertThat(rewriter.rewrite(paramOrder, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten()).isFalse();

        // 2. Subquery with FOR UPDATE must preserve ORDER BY
        String forUpdate = "SELECT s.id FROM (SELECT id FROM orders ORDER BY id FOR UPDATE) s";
        assertThat(rewriter.rewrite(forUpdate, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten()).isFalse();

        // 3. Quoted case-sensitive columns ("Status" vs status) must NOT be collapsed into IN
        String quotedCase = "SELECT id FROM orders WHERE \"Status\" = 'open' OR status = 'closed'";
        assertThat(rewriter.rewrite(quotedCase, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten()).isFalse();

        // 4. LEFT JOIN outer query must NOT rewrite NOT IN -> NOT EXISTS (unmatched rows become NULL!)
        TableMetadata customers = new TableMetadata("public", "customers",
                Map.of("id", new ColumnMetadata("id", "bigint", false)), List.of("id"), List.of());
        TableMetadata orders = new TableMetadata("public", "orders",
                Map.of("customer_id", new ColumnMetadata("customer_id", "bigint", false)),
                List.of("customer_id"), List.of());
        TableMetadata blocked = new TableMetadata("public", "blocked",
                Map.of("customer_id", new ColumnMetadata("customer_id", "bigint", false)),
                List.of("customer_id"), List.of());
        SchemaMetadata schema = (s, t) -> switch (t.toLowerCase()) {
            case "customers" -> Optional.of(customers);
            case "orders" -> Optional.of(orders);
            case "blocked" -> Optional.of(blocked);
            default -> Optional.empty();
        };
        String leftJoinNotIn = "SELECT c.id FROM customers c LEFT JOIN orders o ON o.customer_id = c.id "
                + "WHERE o.customer_id NOT IN (SELECT b.customer_id FROM blocked b)";
        RewriteResult res = rewriter.rewrite(leftJoinNotIn, schema, RewriteOptions.allSafe());
        assertThat(res.rewritten()).isFalse();
    }

    @Test
    void modeResolverIsCaseInsensitiveAndAuditLogAlwaysRecordsEngineBypassAndSqlParserNeverLeaksLiterals() {
        // Case-insensitive ModeResolver prevents silent fail-open on lowercase config keys
        ModeResolver resolver = new ModeResolver(Mode.OBSERVE, Map.of("guard_write_without_where", Mode.ENFORCE));
        assertThat(resolver.modeOf(new WriteWithoutWhereRule())).isEqualTo(Mode.ENFORCE);

        // AuditLogListener with default ERROR threshold still forwards WARN ENGINE_BYPASS to SIEM
        List<String> siemRecords = new ArrayList<>();
        AuditLogListener audit = new AuditLogListener(Severity.ERROR, siemRecords::add);
        audit.onFinding(new Finding(
                "ENGINE_BYPASS", Severity.WARN, Mode.OBSERVE, "abc123",
                "bypassed (all): ticket", null, null, Clock.systemUTC().instant()));
        assertThat(siemRecords).hasSize(1);
        assertThat(siemRecords.get(0)).contains("ENGINE_BYPASS");

        // Nested OptzBypass composes suppressed rules and rejects blank IDs
        assertThatThrownBy(() -> OptzBypass.suppressRules(List.of("  "), "reason", () -> {}))
                .isInstanceOf(IllegalArgumentException.class);
        OptzBypass.suppressRules(Set.of("RULE_A"), "outer", () -> {
            OptzBypass.suppressRules(Set.of("RULE_B"), "inner", () -> {
                assertThat(OptzBypass.current().suppresses("RULE_A")).isTrue();
                assertThat(OptzBypass.current().suppresses("RULE_B")).isTrue();
            });
            assertThat(OptzBypass.current().suppresses("RULE_A")).isTrue();
            assertThat(OptzBypass.current().suppresses("RULE_B")).isFalse();
        });

        // SqlStatementParser failureMessage never contains raw SQL literals
        SqlStatementParser parser = CachingSqlParser.create(ParserConfig.defaults());
        SqlStatementInfo failed = parser.parse("SELECT 'TOP_SECRET_PASSWORD_999' FROM ???");
        if (failed.errorMessage() != null) {
            assertThat(failed.errorMessage()).doesNotContain("TOP_SECRET_PASSWORD_999");
        }

        // 3-part catalog.schema.table resolves correctly via SchemaMetadata.findTable
        SchemaMetadata threePart = (s, t) -> ("public".equals(s) && "users".equals(t))
                ? Optional.of(new TableMetadata("public", "users", Map.of(), List.of()))
                : Optional.empty();
        assertThat(threePart.findTable("mydb.public.users")).isPresent();
    }
}
