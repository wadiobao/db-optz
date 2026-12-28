package io.github.wadiobao.sqloptz.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.wadiobao.sqloptz.api.Finding;
import io.github.wadiobao.sqloptz.api.Mode;
import io.github.wadiobao.sqloptz.api.Severity;
import io.github.wadiobao.sqloptz.api.SqlOptzBypass;
import io.github.wadiobao.sqloptz.api.SqlStatementInfo;
import io.github.wadiobao.sqloptz.api.metadata.ColumnMetadata;
import io.github.wadiobao.sqloptz.api.metadata.IndexMetadata;
import io.github.wadiobao.sqloptz.api.metadata.SchemaMetadata;
import io.github.wadiobao.sqloptz.api.metadata.TableMetadata;
import io.github.wadiobao.sqloptz.api.metadata.TableStatsMetadata;
import io.github.wadiobao.sqloptz.api.rewrite.RewriteOptions;
import io.github.wadiobao.sqloptz.api.rewrite.RewriteResult;
import io.github.wadiobao.sqloptz.audit.AuditLogListener;
import io.github.wadiobao.sqloptz.engine.ModeResolver;
import io.github.wadiobao.sqloptz.engine.Outcome;
import io.github.wadiobao.sqloptz.engine.RuleEngine;
import io.github.wadiobao.sqloptz.engine.RuleRegistry;
import io.github.wadiobao.sqloptz.internal.parse.ParserConfig;
import io.github.wadiobao.sqloptz.internal.parse.SqlParser;
import io.github.wadiobao.sqloptz.rewrite.SafeSqlRewriter;
import io.github.wadiobao.sqloptz.rule.fintech.LedgerAppendOnlyRule;
import io.github.wadiobao.sqloptz.rule.fintech.PiiColumnAccessRule;
import io.github.wadiobao.sqloptz.rule.guard.TableColumnAllowlistRule;
import io.github.wadiobao.sqloptz.rule.guard.WriteWithoutWhereRule;
import io.github.wadiobao.sqloptz.rule.lint.UnboundedSelectRule;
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
    void cteAliasShadowingCannotBypassPiiOrColumnAllowlistGuards() {
        RuleEngine engine = new RuleEngine(
                new SqlParser(ParserConfig.defaults()),
                new RuleRegistry(List.of(
                        PiiColumnAccessRule.strict(PiiColumnAccessRule.DEFAULT_PII_PATTERNS),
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
    void insertOnConflictDoUpdateIsBlockedOnAppendOnlyLedger() {
        RuleEngine engine = new RuleEngine(
                new SqlParser(ParserConfig.defaults()),
                new RuleRegistry(List.of(LedgerAppendOnlyRule.of("ledger_entries"))),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false);

        // Plain INSERT and ON CONFLICT DO NOTHING remain allowed
        assertThat(engine.evaluate("INSERT INTO ledger_entries (id, amount) VALUES (1, 100)").allowed()).isTrue();
        assertThat(engine.evaluate(
                "INSERT INTO ledger_entries (id, amount) VALUES (1, 100) ON CONFLICT (id) DO NOTHING").allowed())
                .isTrue();

        // ON CONFLICT DO UPDATE mutates existing rows -> MUST be blocked
        Outcome upsert = engine.evaluate(
                "INSERT INTO ledger_entries (id, amount) VALUES (1, 0) "
                        + "ON CONFLICT (id) DO UPDATE SET amount = EXCLUDED.amount");
        assertThat(upsert.allowed()).isFalse();
        assertThat(upsert.violation().getRuleId()).isEqualTo("GUARD_LEDGER_APPEND_ONLY");
    }

    @Test
    void extendedTautologiesAreBlockedByWriteWithoutWhere() {
        RuleEngine engine = new RuleEngine(
                new SqlParser(ParserConfig.defaults()),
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
                new SqlParser(ParserConfig.defaults()),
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

        // Nested SqlOptzBypass composes suppressed rules and rejects blank IDs
        assertThatThrownBy(() -> SqlOptzBypass.suppressRules(List.of("  "), "reason", () -> {}))
                .isInstanceOf(IllegalArgumentException.class);
        SqlOptzBypass.suppressRules(Set.of("RULE_A"), "outer", () -> {
            SqlOptzBypass.suppressRules(Set.of("RULE_B"), "inner", () -> {
                assertThat(SqlOptzBypass.current().suppresses("RULE_A")).isTrue();
                assertThat(SqlOptzBypass.current().suppresses("RULE_B")).isTrue();
            });
            assertThat(SqlOptzBypass.current().suppresses("RULE_A")).isTrue();
            assertThat(SqlOptzBypass.current().suppresses("RULE_B")).isFalse();
        });

        // SqlParser failureMessage never contains raw SQL literals
        SqlParser parser = new SqlParser(ParserConfig.defaults());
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
