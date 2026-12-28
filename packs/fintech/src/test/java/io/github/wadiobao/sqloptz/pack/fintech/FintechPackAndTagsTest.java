package io.github.wadiobao.sqloptz.pack.fintech;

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
import io.github.wadiobao.sqloptz.rule.fintech.LedgerAppendOnlyRule;
import io.github.wadiobao.sqloptz.rule.fintech.PiiColumnAccessRule;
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
    }
}
