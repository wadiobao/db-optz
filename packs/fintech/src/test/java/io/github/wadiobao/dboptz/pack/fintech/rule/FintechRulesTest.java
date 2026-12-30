package io.github.wadiobao.dboptz.pack.fintech.rule;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.metadata.SemanticTagParser;
import io.github.wadiobao.dboptz.kernel.audit.AuditLogListener;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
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
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FintechRulesTest {

    private static RuleEngine engine(SchemaMetadata schema, SqlRule... rules) {
        return new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(List.of(rules)),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false,
                schema);
    }

    // ---- LedgerAppendOnlyRule ----

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE ledger_entries SET amount = 0 WHERE id = 1",
            "DELETE FROM ledger_entries WHERE id = 1",
            "TRUNCATE ledger_entries",
            "DROP TABLE ledger_entries",
            "ALTER TABLE ledger_entries ADD COLUMN hack TEXT",
            "SELECT 1 INTO ledger_entries",
            "UPDATE public.ledger_entries SET amount = 99 WHERE id = 2",
            "WITH d AS (DELETE FROM ledger_entries WHERE id = 1 RETURNING *) SELECT * FROM d",
            "WITH u AS (UPDATE journal_entries SET debit = 0 WHERE id = 1 RETURNING *) SELECT * FROM u"
    })
    void blocksMutationsOnAppendOnlyLedgerTables(String sql) {
        RuleEngine engine = engine(SchemaMetadata.EMPTY, LedgerAppendOnlyRule.of("ledger_entries", "journal_entries"));
        Outcome outcome = engine.evaluate(sql);
        assertThat(outcome.allowed()).as(sql).isFalse();
        assertThat(outcome.violation().getRuleId()).isEqualTo("GUARD_LEDGER_APPEND_ONLY");
        assertThat(outcome.violation().getSQLState()).isEqualTo("SO001");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT id, amount FROM ledger_entries WHERE account_id = 10",
            "INSERT INTO ledger_entries (account_id, amount) VALUES (10, 500)",
            // Reading ledger_entries to populate another table must remain allowed
            "INSERT INTO daily_summary SELECT account_id, sum(amount) FROM ledger_entries GROUP BY account_id",
            "UPDATE orders SET status = 'PAID' WHERE id = 1"
    })
    void allowsReadsAndInsertsOnLedgerTables(String sql) {
        RuleEngine engine = engine(SchemaMetadata.EMPTY, LedgerAppendOnlyRule.of("ledger_entries"));
        assertThat(engine.evaluate(sql).allowed()).as(sql).isTrue();
    }

    // ---- PiiColumnAccessRule ----

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT id, ssn FROM customers WHERE id = 1",
            "SELECT c.card_number FROM customers c",
            "SELECT id FROM customers WHERE national_id = '123'",
            "SELECT api_secret FROM service_keys",
            "SELECT refresh_token FROM sessions"
    })
    void advisoryModeWarnsOnPiiColumnAccess(String sql) {
        RuleEngine engine = engine(SchemaMetadata.EMPTY, PiiColumnAccessRule.advisory());
        Outcome outcome = engine.evaluate(sql);
        assertThat(outcome.allowed()).isTrue();
        assertThat(outcome.findings())
                .as(sql)
                .hasSize(1)
                .first()
                .satisfies(f -> {
                    assertThat(f.ruleId()).isEqualTo("LINT_PII_COLUMN_ACCESS");
                    assertThat(f.severity()).isEqualTo(Severity.WARN);
                });
    }

    @Test
    void detectsSelectStarExposingPiiViaSchemaMetadataAndSupportsStrictBlocking() {
        TableMetadata customers = new TableMetadata(
                "public",
                "customers",
                Map.of(
                        "id", new ColumnMetadata("id", "bigint", false),
                        "cccd", new ColumnMetadata("cccd", "text", false)),
                List.of("id", "cccd"),
                List.of());
        SchemaMetadata schema = (s, t) -> "customers".equalsIgnoreCase(t) ? Optional.of(customers) : Optional.empty();

        RuleEngine advisory = engine(schema, PiiColumnAccessRule.advisory());
        Outcome warn = advisory.evaluate("SELECT * FROM customers");
        assertThat(warn.allowed()).isTrue();
        assertThat(warn.findings()).extracting(Finding::ruleId).containsExactly("LINT_PII_COLUMN_ACCESS");

        RuleEngine strict = engine(schema, PiiColumnAccessRule.strict(PiiColumnAccessRule.DEFAULT_PII_PATTERNS));
        Outcome blocked = strict.evaluate("SELECT * FROM customers");
        assertThat(blocked.allowed()).isFalse();
        assertThat(blocked.violation().getRuleId()).isEqualTo("GUARD_PII_COLUMN_ACCESS");

        // Non-PII column passes cleanly
        assertThat(strict.evaluate("SELECT id FROM customers WHERE id = 1").allowed()).isTrue();
    }

    // ---- BalanceAtomicUpdateRule ----

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE wallets SET balance = ? WHERE id = ?",
            "UPDATE wallets SET balance = 500 WHERE id = 1",
            "UPDATE wallets SET balance = balance - ? WHERE id = ?",
            "UPDATE wallets SET balance = balance - ? WHERE id = ? AND (balance >= ? OR 1 = 1)",
            "UPDATE public.wallets SET balance = ? WHERE id = ?"
    })
    void balanceRuleBlocksBlindOverwritesAndUnguardedDebits(String sql) {
        RuleEngine engine = engine(SchemaMetadata.EMPTY, BalanceAtomicUpdateRule.of("wallets.balance"));
        Outcome outcome = engine.evaluate(sql);
        assertThat(outcome.allowed()).as(sql).isFalse();
        assertThat(outcome.violation().getRuleId()).isEqualTo("GUARD_BALANCE_ATOMIC_UPDATE");
        assertThat(outcome.violation().getSQLState()).isEqualTo("SO001");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE wallets SET balance = balance - ? WHERE id = ? AND balance >= ?",
            "UPDATE wallets SET balance = balance + ? WHERE id = ? AND balance >= 0",
            "UPDATE wallets SET balance = balance - 50 WHERE id = 1 AND balance >= 50",
            "UPDATE wallets SET balance = ?, version = version + 1 WHERE id = ? AND version = ?",
            "UPDATE wallets SET balance = ?, opt_lock = opt_lock + 1 WHERE id = ? AND opt_lock = ?",
            "UPDATE wallets SET label = ? WHERE id = ?",
            "UPDATE orders SET balance = ? WHERE id = ?",
            "INSERT INTO wallets (id, label) VALUES (1, 'ok') ON CONFLICT (id) DO UPDATE SET label = 'ok'"
    })
    void balanceRuleAllowsGuardedRelativeDebitsOptimisticLocksAndOtherColumns(String sql) {
        RuleEngine engine = engine(SchemaMetadata.EMPTY, BalanceAtomicUpdateRule.of("wallets.balance"));
        assertThat(engine.evaluate(sql).allowed()).as(sql).isTrue();
    }

    @Test
    void balanceRuleHonorsDbOptzBalanceSemanticTag() {
        TableMetadata accounts = new TableMetadata(
                "public",
                "accounts",
                Map.of(
                        "id", new ColumnMetadata("id", "bigint", false),
                        "available_funds", new ColumnMetadata(
                                "available_funds", "numeric", false, SemanticTagParser.parse("Funds @dboptz:balance"))),
                List.of("id", "available_funds"),
                List.of(),
                TableStatsMetadata.UNKNOWN,
                List.of(),
                List.of(),
                Map.of());
        SchemaMetadata schema = (s, t) -> "accounts".equalsIgnoreCase(t) ? Optional.of(accounts) : Optional.empty();
        RuleEngine engine = engine(schema, new BalanceAtomicUpdateRule(List.of(), List.of(), true));

        assertThat(engine.evaluate("UPDATE accounts SET available_funds = ? WHERE id = ?").allowed()).isFalse();
        assertThat(engine.evaluate(
                "UPDATE accounts SET available_funds = available_funds - ? WHERE id = ? AND available_funds >= ?")
                .allowed()).isTrue();
    }

    // ---- PiiBulkExportGuardRule ----

    private static SchemaMetadata customersSchemaWithPkAndUniqueEmail() {
        TableMetadata customers = new TableMetadata(
                "public",
                "customers",
                Map.of(
                        "id", new ColumnMetadata("id", "bigint", false),
                        "email", new ColumnMetadata("email", "text", false),
                        "cccd", new ColumnMetadata("cccd", "text", false),
                        "status", new ColumnMetadata("status", "text", false)),
                List.of("id", "email", "cccd", "status"),
                List.of(
                        new IndexMetadata("customers_pkey", "btree", List.of("id"), java.util.Set.of(), true, true),
                        new IndexMetadata("customers_email_uidx", "btree", List.of("email"), java.util.Set.of(), true, false)));
        return (s, t) -> "customers".equalsIgnoreCase(t) ? Optional.of(customers) : Optional.empty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT cccd FROM customers",
            "SELECT cccd FROM customers LIMIT 500",
            "SELECT cccd FROM customers LIMIT ?",
            "SELECT * FROM customers LIMIT 500",
            "SELECT cccd FROM customers WHERE id IN (?, ?)",
            "SELECT cccd FROM customers WHERE id = ANY(?)",
            "SELECT cccd FROM customers WHERE id = ? OR 1 = 1",
            "SELECT cccd FROM customers WHERE EXISTS (SELECT 1 FROM customers c2 WHERE c2.id = ?)",
            "SELECT cccd FROM customers WHERE id = ? UNION ALL SELECT cccd FROM customers"
    })
    void piiBulkExportGuardBlocksUnboundedOrMultiRowPiiQueries(String sql) {
        RuleEngine engine = engine(
                customersSchemaWithPkAndUniqueEmail(),
                new PiiBulkExportGuardRule(PiiColumnAccessRule.DEFAULT_PII_PATTERNS, 100));
        Outcome outcome = engine.evaluate(sql);
        assertThat(outcome.allowed()).as(sql).isFalse();
        assertThat(outcome.violation().getRuleId()).isEqualTo("GUARD_PII_BULK_EXPORT");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT cccd FROM customers LIMIT 50",
            "SELECT cccd FROM customers WHERE id = ?",
            "SELECT cccd FROM customers WHERE email = ?",
            "SELECT id, status FROM customers",
            "SELECT COUNT(cccd) FROM customers WHERE cccd IS NOT NULL"
    })
    void piiBulkExportGuardAllowsBoundedLimitPointLookupAndNonPiiQueries(String sql) {
        RuleEngine engine = engine(
                customersSchemaWithPkAndUniqueEmail(),
                new PiiBulkExportGuardRule(PiiColumnAccessRule.DEFAULT_PII_PATTERNS, 100));
        assertThat(engine.evaluate(sql).allowed()).as(sql).isTrue();
    }

    // ---- PiiReadAuditRule & unthrottled SIEM delivery ----

    @Test
    void piiReadAuditRuleEmitsUnthrottledSiemEventsEvenUnderErrorCutoff() {
        RuleEngine engine = engine(
                customersSchemaWithPkAndUniqueEmail(),
                new PiiReadAuditRule(PiiColumnAccessRule.DEFAULT_PII_PATTERNS));

        // Non-PII and COUNT(cccd) do not emit AUDIT_PII_READ
        assertThat(engine.evaluate("SELECT id FROM customers WHERE id = ?").findings()).isEmpty();
        assertThat(engine.evaluate("SELECT COUNT(cccd) FROM customers WHERE cccd IS NOT NULL").findings()).isEmpty();

        // Legitimate PII point-lookup is allowed AND emits AUDIT_PII_READ (INFO)
        Outcome outcome1 = engine.evaluate("SELECT cccd FROM customers WHERE id = ?");
        Outcome outcome2 = engine.evaluate("SELECT cccd FROM customers WHERE id = ?");
        assertThat(outcome1.allowed()).isTrue();
        assertThat(outcome1.findings())
                .hasSize(1)
                .first()
                .satisfies(f -> {
                    assertThat(f.ruleId()).isEqualTo("AUDIT_PII_READ");
                    assertThat(f.severity()).isEqualTo(Severity.INFO);
                });

        // Verify FindingPublisher + AuditLogListener deliver EVERY AUDIT_PII_READ to SIEM JSON
        // even when minSeverity=ERROR and logThrottle=5m.
        List<String> siemRecords = new ArrayList<>();
        FindingPublisher publisher = new FindingPublisher(
                Severity.ERROR,
                Duration.ofMinutes(5),
                List.of(new AuditLogListener(Severity.ERROR, siemRecords::add)));
        publisher.publish(outcome1.findings());
        publisher.publish(outcome2.findings());

        assertThat(siemRecords).hasSize(2);
        assertThat(siemRecords.get(0)).contains("\"ruleId\":\"AUDIT_PII_READ\"").contains("\"severity\":\"INFO\"");
    }

    // ---- PiiColumnAccessRule ignoreCountAndNullChecks ----

    @Test
    void piiIgnoreCountAndNullChecksReducesFalsePositivesWithoutAllowingOraclesOrLeaks() {
        RuleEngine strict = engine(
                customersSchemaWithPkAndUniqueEmail(),
                PiiColumnAccessRule.strict(PiiColumnAccessRule.DEFAULT_PII_PATTERNS, true));

        // Allowed: pure cardinality and nullability checks return no PII values
        assertThat(strict.evaluate("SELECT COUNT(cccd) FROM customers WHERE cccd IS NOT NULL").allowed()).isTrue();
        assertThat(strict.evaluate("SELECT id FROM customers WHERE cccd IS NULL").allowed()).isTrue();

        // Blocked: value-returning expressions, blind CASE WHEN oracles, wildcards, and DML RETURNING
        assertThat(strict.evaluate("SELECT cccd FROM customers WHERE id = ?").allowed()).isFalse();
        assertThat(strict.evaluate("SELECT LOWER(cccd) FROM customers WHERE id = ?").allowed()).isFalse();
        assertThat(strict.evaluate(
                "SELECT CASE WHEN cccd LIKE '0%' THEN 1 ELSE 0 END FROM customers").allowed()).isFalse();
        assertThat(strict.evaluate(
                "SELECT COUNT(CASE WHEN cccd LIKE '0%' THEN 1 END) FROM customers").allowed()).isFalse();
        assertThat(strict.evaluate("SELECT * FROM customers WHERE id = ?").allowed()).isFalse();
        assertThat(strict.evaluate("UPDATE customers SET status = 'OK' WHERE id = ? RETURNING cccd").allowed())
                .isFalse();
    }

    // ---- Wave B Red-Team Regression Tests ----

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE wallets SET balance = balance - balance + ? WHERE id = ? AND balance >= 0",
            "UPDATE wallets SET balance = 0 * balance + 1000000 WHERE id = 1 AND balance >= 0",
            "UPDATE wallets SET balance = COALESCE(?, balance) WHERE id = ? AND balance >= 0",
            "UPDATE wallets w SET balance = src.balance FROM staging src WHERE w.id = src.id AND w.balance >= 0",
            "INSERT INTO wallets (id, balance) VALUES (1, 999999) ON CONFLICT (id) DO UPDATE SET balance = 999999",
            "MERGE INTO wallets w USING (SELECT 1 AS id) s ON w.id = s.id WHEN MATCHED THEN UPDATE SET balance = 999999",
            "UPDATE wallets SET balance = balance - 1000000 WHERE id = 1 AND balance <= 999999999",
            "UPDATE wallets SET balance = balance - 1000000 WHERE id = 1 AND balance >= -100",
            "UPDATE wallets SET balance = balance - 1000000 WHERE id = 1 AND balance >= 0",
            "UPDATE wallets SET balance = 500, version = version + 1 WHERE id = 1 AND version IN (1, 2, 3)",
            "UPDATE wallets SET balance = 500, version = version + 1 WHERE id = 1 AND version = ANY(?)",
            "UPDATE wallets SET balance = 500 WHERE id = 1 AND version = ?",
            "COPY wallets FROM STDIN",
            "TRUNCATE wallets"
    })
    void waveBRedTeamBalanceAtomicUpdateBlocksAllBypasses(String sql) {
        RuleEngine engine = engine(SchemaMetadata.EMPTY, BalanceAtomicUpdateRule.of("wallets.balance"));
        Outcome outcome = engine.evaluate(sql);
        assertThat(outcome.allowed()).as(sql).isFalse();
        assertThat(outcome.violation().getRuleId()).isEqualTo("GUARD_BALANCE_ATOMIC_UPDATE");
    }

    @Test
    void waveBRedTeamMultiDropThreePartCatalogAndUnqualifiedBalanceLookup() {
        // Security P0 #7: Multi-table DROP TABLE
        RuleEngine ledger = engine(SchemaMetadata.EMPTY, LedgerAppendOnlyRule.of("public.ledger_entries"));
        assertThat(ledger.evaluate("DROP TABLE other_tbl, public.ledger_entries").allowed()).isFalse();
        assertThat(ledger.evaluate("DROP TABLE other_tbl, ledger_entries").allowed()).isFalse();

        // Security P1 #16: 3-part catalog.schema.table for Ledger and Balance + 1-part lookup for 2-part Balance config
        assertThat(ledger.evaluate("DELETE FROM mydb.public.ledger_entries WHERE id = 1").allowed()).isFalse();
        assertThat(ledger.evaluate("UPDATE mydb.public.ledger_entries SET amount = 0 WHERE id = 1").allowed())
                .isFalse();

        RuleEngine qualBalance = engine(SchemaMetadata.EMPTY, BalanceAtomicUpdateRule.of("public.wallets.balance"));
        assertThat(qualBalance.evaluate("UPDATE wallets SET balance = 500 WHERE id = 1").allowed()).isFalse();
        assertThat(qualBalance.evaluate("UPDATE mydb.public.wallets SET balance = 500 WHERE id = 1").allowed())
                .isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT FIRST_VALUE(cccd) OVER (PARTITION BY id) FROM customers",
            "SELECT ARRAY[cccd] FROM customers",
            "SELECT TRIM(cccd) FROM customers",
            "SELECT OVERLAY(cccd PLACING '' FROM 1 FOR 0) FROM customers",
            "SELECT SUBSTRING(cccd FROM 1 FOR 20) FROM customers",
            "SELECT COUNT(*) FILTER (WHERE cccd LIKE '0%') FROM customers",
            "SELECT COUNT(DISTINCT cccd) FROM customers",
            "SELECT id FROM customers WHERE cccd LIKE '0%'",
            "SELECT id FROM customers ORDER BY cccd",
            "SELECT COUNT(*) FROM customers GROUP BY cccd",
            "SELECT id FROM customers GROUP BY id, cccd HAVING cccd LIKE '0%'",
            "UPDATE customers SET status = status RETURNING id, cccd",
            "DELETE FROM customers RETURNING id, cccd",
            "INSERT INTO customers (id, cccd) VALUES (1, '0123') RETURNING id, cccd",
            "COPY customers TO STDOUT",
            "COPY customers (cccd) TO STDOUT"
    })
    void waveBRedTeamPiiAstGapsDmlReturningAndCopyCaughtAcrossAllFintechPiiRules(String sql) {
        SchemaMetadata schema = customersSchemaWithPkAndUniqueEmail();
        RuleEngine strictPii = engine(schema, PiiColumnAccessRule.strict(PiiColumnAccessRule.DEFAULT_PII_PATTERNS, true));
        RuleEngine bulkGuard = engine(schema, new PiiBulkExportGuardRule(PiiColumnAccessRule.DEFAULT_PII_PATTERNS, 100));
        RuleEngine auditRule = engine(schema, new PiiReadAuditRule(PiiColumnAccessRule.DEFAULT_PII_PATTERNS));

        assertThat(strictPii.evaluate(sql).allowed()).as("strict: " + sql).isFalse();
        assertThat(bulkGuard.evaluate(sql).allowed()).as("bulk: " + sql).isFalse();
        assertThat(auditRule.evaluate(sql).findings())
                .as("audit: " + sql)
                .extracting(Finding::ruleId)
                .contains("AUDIT_PII_READ");
    }

    @Test
    void waveBRedTeamPiiWildcardWithoutSchemaCopyWithoutSchemaPartialAndExpressionUniqueIndexesAndFastPath() {
        // Security P0 #6 & P1 #17: COPY / SELECT * / TABLE fail closed without SchemaMetadata
        RuleEngine strictEmpty = engine(
                SchemaMetadata.EMPTY, PiiColumnAccessRule.strict(PiiColumnAccessRule.DEFAULT_PII_PATTERNS, true));
        RuleEngine bulkEmpty = engine(
                SchemaMetadata.EMPTY, new PiiBulkExportGuardRule(PiiColumnAccessRule.DEFAULT_PII_PATTERNS, 100));
        RuleEngine auditEmpty = engine(
                SchemaMetadata.EMPTY, new PiiReadAuditRule(PiiColumnAccessRule.DEFAULT_PII_PATTERNS));

        assertThat(strictEmpty.evaluate("COPY customers TO STDOUT").allowed()).isFalse();
        assertThat(bulkEmpty.evaluate("COPY customers TO STDOUT").allowed()).isFalse();
        assertThat(bulkEmpty.evaluate("SELECT * FROM customers").allowed()).isFalse();
        assertThat(bulkEmpty.evaluate("TABLE customers").allowed()).isFalse();
        assertThat(bulkEmpty.evaluate("SELECT * FROM customers LIMIT 500").allowed()).isFalse();
        assertThat(bulkEmpty.evaluate("SELECT * FROM customers LIMIT 50").allowed()).isTrue();
        assertThat(auditEmpty.evaluate("COPY customers TO STDOUT").findings())
                .extracting(Finding::ruleId).contains("AUDIT_PII_READ");

        // Security P0 #8: Single-row PK UPDATE ... RETURNING allowed by bulk guard but still audited
        SchemaMetadata pkSchema = customersSchemaWithPkAndUniqueEmail();
        RuleEngine bulkPk = engine(pkSchema, new PiiBulkExportGuardRule(PiiColumnAccessRule.DEFAULT_PII_PATTERNS, 100));
        RuleEngine auditPk = engine(pkSchema, new PiiReadAuditRule(PiiColumnAccessRule.DEFAULT_PII_PATTERNS));
        assertThat(bulkPk.evaluate("UPDATE customers SET status = 'OK' WHERE id = ? RETURNING id, cccd").allowed())
                .isTrue();
        assertThat(auditPk.evaluate("UPDATE customers SET status = 'OK' WHERE id = ? RETURNING id, cccd").findings())
                .extracting(Finding::ruleId).contains("AUDIT_PII_READ");

        // Security P1 #19: Composite expression unique index and partial unique index are NOT point lookups
        TableMetadata trickyIndexes = new TableMetadata(
                "public",
                "customers",
                Map.of(
                        "id", new ColumnMetadata("id", "bigint", false),
                        "tenant_id", new ColumnMetadata("tenant_id", "bigint", false),
                        "full_name", new ColumnMetadata("full_name", "text", false),
                        "cccd", new ColumnMetadata("cccd", "text", false)),
                List.of("id", "tenant_id", "full_name", "cccd"),
                List.of(
                        new IndexMetadata("uq_tenant_lower_name", "btree",
                                List.of("tenant_id"), java.util.Set.of("lower(full_name)"), true, false, false),
                        new IndexMetadata("uq_tenant_partial", "btree",
                                List.of("tenant_id"), java.util.Set.of(), true, false, true)));
        SchemaMetadata trickySchema = (s, t) ->
                "customers".equalsIgnoreCase(t) ? Optional.of(trickyIndexes) : Optional.empty();
        RuleEngine bulkTricky = engine(
                trickySchema, new PiiBulkExportGuardRule(PiiColumnAccessRule.DEFAULT_PII_PATTERNS, 100));
        assertThat(bulkTricky.evaluate("SELECT cccd FROM customers WHERE tenant_id = ?").allowed()).isFalse();

        // Perf P1 #3: Multi-statement SQL does not cross-contaminate sibling statements AND
        // O(1) outerLimit <= maxExportRows fast-path runs before schema/PII inspection
        assertThat(bulkPk.evaluate("SELECT cccd FROM customers LIMIT 10; SELECT id, status FROM customers").allowed())
                .isTrue();
        java.util.concurrent.atomic.AtomicInteger schemaLookups = new java.util.concurrent.atomic.AtomicInteger();
        SchemaMetadata countingSchema = (s, t) -> {
            schemaLookups.incrementAndGet();
            return pkSchema.findTable(s, t);
        };
        RuleEngine fastPathEng = engine(
                countingSchema, new PiiBulkExportGuardRule(PiiColumnAccessRule.DEFAULT_PII_PATTERNS, 100));
        assertThat(fastPathEng.evaluate("SELECT cccd FROM customers LIMIT 10").allowed()).isTrue();
        assertThat(schemaLookups.get()).isZero();
    }
}
