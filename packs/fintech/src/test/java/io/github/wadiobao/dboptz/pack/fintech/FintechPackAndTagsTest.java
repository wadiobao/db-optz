package io.github.wadiobao.dboptz.pack.fintech;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.kernel.api.Mode;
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
import io.github.wadiobao.dboptz.pack.fintech.rule.LedgerAppendOnlyRule;
import io.github.wadiobao.dboptz.pack.fintech.rule.PiiColumnAccessRule;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class FintechPackAndTagsTest {

    @Test
    void serviceLoaderDiscoversFintechPackAndCreatesRules() {
        List<RulePack> packs = RulePackLoader.discover();
        assertThat(packs).extracting(RulePack::id).contains("fintech");

        FintechRulePack pack = new FintechRulePack();
        List<SqlRule> rules = pack.createRules(new RulePackConfig(Map.of(
                "ledger-tables", List.of("ledger_entries"),
                "pii-enabled", true,
                "pii-blocking", true)));
        assertThat(rules).extracting(SqlRule::id)
                .containsExactly("GUARD_LEDGER_APPEND_ONLY", "GUARD_PII_COLUMN_ACCESS");

        List<SqlRule> fullRules = pack.createRules(new RulePackConfig(Map.of(
                "ledger-tables", List.of("ledger_entries"),
                "balance-columns", List.of("wallets.balance"),
                "optimistic-lock-columns", List.of("version"),
                "pii-enabled", true,
                "pii-blocking", false,
                "pii-max-export-rows", 100,
                "pii-audit-reads", true,
                "pii-ignore-count-and-null-checks", true)));
        assertThat(fullRules).extracting(SqlRule::id)
                .containsExactlyInAnyOrder(
                        "GUARD_LEDGER_APPEND_ONLY",
                        "GUARD_BALANCE_ATOMIC_UPDATE",
                        "LINT_PII_COLUMN_ACCESS",
                        "GUARD_PII_BULK_EXPORT",
                        "AUDIT_PII_READ");
        assertThat(pack.knownRuleIds()).containsExactlyInAnyOrder(
                "GUARD_LEDGER_APPEND_ONLY",
                "GUARD_BALANCE_ATOMIC_UPDATE",
                "GUARD_PII_COLUMN_ACCESS",
                "LINT_PII_COLUMN_ACCESS",
                "GUARD_PII_BULK_EXPORT",
                "AUDIT_PII_READ");
    }

    @Test
    void semanticTagsProtectAppendOnlyLedgerAndPiiColumnsWithoutYamlTableLists() {
        TableMetadata journal = new TableMetadata(
                "public", "journal_entries",
                Map.of(
                        "id", new ColumnMetadata("id", "bigint", false),
                        "customer_national_code", new ColumnMetadata(
                                "customer_national_code", "text", true, SemanticTagParser.parse("ID @sqloptz:pii"))),
                List.of("id", "customer_national_code"),
                List.of(),
                TableStatsMetadata.UNKNOWN,
                List.of(),
                List.of(),
                SemanticTagParser.parse("Immutable ledger @sqloptz:append-only"));
        SchemaMetadata schema = (s, t) -> "journal_entries".equalsIgnoreCase(t)
                ? Optional.of(journal) : Optional.empty();

        RuleEngine engine = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of(
                        LedgerAppendOnlyRule.fromSchemaTagsOnly(),
                        PiiColumnAccessRule.strict(List.of()))),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false,
                schema);

        // Append-only enforced via @sqloptz:append-only tag (including ON CONFLICT DO UPDATE)
        assertThat(engine.evaluate("INSERT INTO journal_entries (id) VALUES (1)").allowed()).isTrue();
        assertThat(engine.evaluate("DELETE FROM journal_entries WHERE id = 1").allowed()).isFalse();
        assertThat(engine.evaluate(
                "INSERT INTO journal_entries (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET id = 2").allowed())
                .isFalse();

        // @sqloptz:pii column tag blocks direct access and SELECT *
        Outcome directPii = engine.evaluate("SELECT customer_national_code FROM journal_entries WHERE id = 1");
        assertThat(directPii.allowed()).isFalse();
        assertThat(directPii.violation().getRuleId()).isEqualTo("GUARD_PII_COLUMN_ACCESS");

        Outcome starPii = engine.evaluate("SELECT * FROM journal_entries WHERE id = 1");
        assertThat(starPii.allowed()).isFalse();

        // CTE alias shadowing still cannot bypass strict PII guard
        Outcome cteShadow = engine.evaluate(
                "WITH j AS (SELECT 1) SELECT j.customer_national_code FROM journal_entries AS j");
        assertThat(cteShadow.allowed()).isFalse();

        // SEC-H4: TABLE <tbl>, DML RETURNING *, and whole-row alias/row_to_json cannot bypass PII guard
        assertThat(engine.evaluate("TABLE journal_entries").allowed()).isFalse();
        assertThat(engine.evaluate("UPDATE users SET updated_at = now() WHERE id = 1 RETURNING *").allowed()).isFalse();
        assertThat(engine.evaluate("SELECT j FROM journal_entries j WHERE j.id = 1").allowed()).isFalse();
        assertThat(engine.evaluate("SELECT row_to_json(j) FROM journal_entries j WHERE j.id = 1").allowed()).isFalse();

        // SEC-H4: Strict PII guard blocks SELECT * fail-closed when SchemaMetadata is EMPTY
        RuleEngine strictNoSchema = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of(PiiColumnAccessRule.strict(PiiColumnAccessRule.DEFAULT_PII_PATTERNS))),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false,
                SchemaMetadata.EMPTY);
        assertThat(strictNoSchema.evaluate("SELECT * FROM users WHERE id = 1").allowed()).isFalse();

        // SEC-H1: Schema-qualified config "public.ledger_entries" blocks unqualified queries
        RuleEngine qualifiedLedger = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of(LedgerAppendOnlyRule.of("public.ledger_entries"))),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false,
                SchemaMetadata.EMPTY);
        assertThat(qualifiedLedger.evaluate("DELETE FROM ledger_entries WHERE id = 1").allowed()).isFalse();
    }
}
