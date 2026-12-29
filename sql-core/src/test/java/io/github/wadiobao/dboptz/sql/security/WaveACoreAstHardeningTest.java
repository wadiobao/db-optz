package io.github.wadiobao.dboptz.sql.security;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzBypass;
import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import io.github.wadiobao.dboptz.kernel.api.metadata.SemanticTagParser;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.sql.api.ColumnRef;
import io.github.wadiobao.dboptz.sql.api.Effects;
import io.github.wadiobao.dboptz.sql.api.QueryComplexity;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementKind;
import io.github.wadiobao.dboptz.sql.api.dialect.GenericSqlDialect;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.api.parse.SqlParserBackend;
import io.github.wadiobao.dboptz.sql.api.parse.SqlStatementParser;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import io.github.wadiobao.dboptz.sql.engine.Outcome;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
import io.github.wadiobao.dboptz.sql.rule.guard.MultiStatementRule;
import io.github.wadiobao.dboptz.sql.rule.guard.ReadOnlyGuardRule;
import io.github.wadiobao.dboptz.sql.rule.guard.TableColumnAllowlistRule;
import io.github.wadiobao.dboptz.sql.rule.guard.WriteWithoutWhereRule;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Red-Team regression suite for Wave A (Core, AST &amp; Parser) P0 and P1 audit findings.
 */
class WaveACoreAstHardeningTest {

    private static final SqlStatementParser PG_PARSER = CachingSqlParser.create(ParserConfig.defaults());

    private static RuleEngine engine(ParserConfig config, SqlRule... rules) {
        return new RuleEngine(
                CachingSqlParser.create(config),
                new RuleRegistry(List.of(rules)),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false);
    }

    private static RuleEngine pgEngine(SqlRule... rules) {
        return engine(ParserConfig.defaults(), rules);
    }

    // ---- 1. Security P0 #2: Non-recursive CTE self-shadowing & unresolved qualified ColumnRef ----

    @Test
    void nonRecursiveCteSelfShadowingPreservesBaseTablesAndQualifiedColumns() {
        StatementInfo ordersCte = PG_PARSER.parse(
                "WITH orders AS (SELECT id, amount FROM orders) SELECT id, amount FROM orders")
                .statements().get(0);
        assertThat(ordersCte.tables()).contains("orders");
        assertThat(ordersCte.scopes()).anySatisfy(s -> {
            assertThat(s.tables()).contains("orders");
            assertThat(s.tableInstances()).containsValue("orders");
        });

        StatementInfo customersCte = PG_PARSER.parse(
                "WITH customers AS (SELECT customers.id, customers.cccd AS c1, customers.password_hash AS c2 "
                        + "FROM customers) SELECT id, c1, c2 FROM customers LIMIT 10")
                .statements().get(0);
        assertThat(customersCte.tables()).contains("customers");
        assertThat(customersCte.columns())
                .contains(new ColumnRef("customers", "cccd"), new ColumnRef("customers", "password_hash"));
        assertThat(customersCte.valueReturningColumns())
                .contains(new ColumnRef("customers", "cccd"), new ColumnRef("customers", "password_hash"));

        // TableColumnAllowlistRule blocks self-named non-recursive CTE reading disallowed columns
        RuleEngine allowlistEngine = pgEngine(
                TableColumnAllowlistRule.builder().allowTable("users", "id", "name").build(),
                new ReadOnlyGuardRule(),
                new MultiStatementRule(true));
        Outcome bypass = allowlistEngine.evaluate(
                "WITH users AS (SELECT u.id, u.password_hash AS name FROM users u) SELECT id, name FROM users");
        assertThat(bypass.allowed()).isFalse();
        assertThat(bypass.violation().getRuleId()).isEqualTo("GUARD_TABLE_COLUMN_ALLOWLIST");

        // Synthetic unresolved qualified ref fails closed against restrictedTables
        SqlParserBackend syntheticBackend = new SqlParserBackend() {
            @Override
            public String name() {
                return "synthetic";
            }

            @Override
            public SqlStatementInfo parseUncached(String sql, String fp, ParserConfig cfg) {
                StatementInfo stmt = new StatementInfo(
                        StatementKind.SELECT,
                        Set.of("users"),
                        Set.of(),
                        Set.of(new ColumnRef("u_unresolved", "password_hash")),
                        Set.of(),
                        false, false, false, false, Set.of(), false, null, Set.of(),
                        new Effects(true, true, false, false, false, false, false, Set.of()));
                return new SqlStatementInfo(ParseStatus.OK, List.of(stmt), null, false, fp);
            }
        };
        RuleEngine syntheticEngine = new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults(), syntheticBackend),
                new RuleRegistry(List.of(
                        TableColumnAllowlistRule.builder().allowTable("users", "id", "name").build())),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                false);
        assertThat(syntheticEngine.evaluate("SELECT u.password_hash FROM users u").allowed()).isFalse();
    }

    // ---- 2. Security P0 #3: Nested wildcards & whole-row table/alias projections ----

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT concat_ws(',', u.*) FROM users u",
            "SELECT concat(u.*) FROM users u",
            "SELECT (u.*) FROM users u",
            "SELECT u.*::text FROM users u",
            "SELECT users FROM users",
            "SELECT u::text FROM users u",
            "SELECT concat(u) FROM users u",
            "SELECT u || '' FROM users u",
            "SELECT COALESCE(u::text, '') FROM users u",
            "UPDATE users u SET name = 'a' WHERE id = 1 RETURNING u::text"
    })
    void nestedWildcardsAndWholeRowProjectionsFlagSelectsAllColumnsAndBlockAllowlist(String sql) {
        StatementInfo stmt = PG_PARSER.parse(sql).statements().get(0);
        assertThat(stmt.selectsAllColumns()).as("selectsAllColumns for: " + sql).isTrue();

        RuleEngine allowlistEngine = pgEngine(
                TableColumnAllowlistRule.builder().allowTable("users", "id", "name").build());
        Outcome outcome = allowlistEngine.evaluate(sql);
        assertThat(outcome.allowed()).as("blocked for: " + sql).isFalse();
        assertThat(outcome.violation().getRuleId()).isEqualTo("GUARD_TABLE_COLUMN_ALLOWLIST");
    }

    @Test
    void plainCountStarDoesNotTriggerSelectsAllColumns() {
        StatementInfo countStar = PG_PARSER.parse("SELECT COUNT(*) FROM users").statements().get(0);
        assertThat(countStar.selectsAllColumns()).isFalse();
    }

    // ---- 3. Security P0 #4: JOIN USING, NATURAL JOIN, positional INSERT, ON CONFLICT ----

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT u.id FROM users u JOIN (VALUES ('guess')) AS v(password_hash) USING (password_hash)",
            "SELECT u.id FROM users u NATURAL JOIN (VALUES ('guess')) AS v(password_hash)",
            "INSERT INTO users VALUES (1, 'alice', 'pwned_hash')",
            "INSERT INTO users SELECT 1, 'alice', 'pwned_hash'",
            "WITH x AS (INSERT INTO users VALUES (1, 'alice', 'pwned_hash') RETURNING id) SELECT id FROM x",
            "INSERT INTO users (id, name) VALUES (1, 'a') ON CONFLICT (password_hash) DO NOTHING"
    })
    void joinUsingNaturalJoinPositionalInsertAndOnConflictAreBlocked(String sql) {
        RuleEngine allowlistEngine = pgEngine(
                TableColumnAllowlistRule.builder()
                        .allowTable("users", "id", "name")
                        .allowTable("orders")
                        .build());
        Outcome outcome = allowlistEngine.evaluate(sql);
        assertThat(outcome.allowed()).as(sql).isFalse();
        assertThat(outcome.violation().getRuleId()).isEqualTo("GUARD_TABLE_COLUMN_ALLOWLIST");
    }

    @Test
    void allowedJoinUsingAndExplicitOnConflictArePermitted() {
        RuleEngine allowlistEngine = pgEngine(
                TableColumnAllowlistRule.builder()
                        .allowTable("users", "id", "name")
                        .allowTable("orders")
                        .build());
        assertThat(allowlistEngine.evaluate(
                "SELECT u.id FROM users u JOIN orders o USING (id)").allowed()).isTrue();
        assertThat(allowlistEngine.evaluate(
                "INSERT INTO users (id, name) VALUES (1, 'a') ON CONFLICT (id) DO NOTHING").allowed()).isTrue();
    }

    // ---- 4. Security P0 #5 (AST): unscopedModifiedTables ----

    @Test
    void unscopedModifiedTablesTracksAllNonScopedMutationsEvenWithSiblingWritableCte() {
        StatementInfo upsertWithCte = PG_PARSER.parse(
                "WITH ok AS (UPDATE orders SET status = 'x' WHERE id = 0 AND tenant_id = ?) "
                        + "INSERT INTO orders (id, tenant_id, status) VALUES (42, 999, 'pwned') "
                        + "ON CONFLICT (id) DO UPDATE SET status = 'pwned', tenant_id = 1")
                .statements().get(0);
        assertThat(upsertWithCte.unscopedModifiedTables()).contains("orders");

        StatementInfo mergeWithCte = PG_PARSER.parse(
                "WITH ok AS (DELETE FROM orders WHERE id = 0 AND tenant_id = ?) "
                        + "MERGE INTO orders o USING plans p ON o.id = p.id WHEN MATCHED THEN DELETE")
                .statements().get(0);
        assertThat(mergeWithCte.unscopedModifiedTables()).contains("orders");

        assertThat(PG_PARSER.parse("TRUNCATE orders").statements().get(0).unscopedModifiedTables())
                .contains("orders");
        assertThat(PG_PARSER.parse("ALTER TABLE orders ADD COLUMN x int").statements().get(0).unscopedModifiedTables())
                .contains("orders");
        assertThat(PG_PARSER.parse("SELECT id INTO backup_orders FROM orders")
                .statements().get(0).unscopedModifiedTables()).contains("backup_orders");

        // Regular scoped UPDATE/DELETE are NOT in unscopedModifiedTables
        assertThat(PG_PARSER.parse("UPDATE orders SET status = 'x' WHERE id = 1")
                .statements().get(0).unscopedModifiedTables()).isEmpty();
        assertThat(PG_PARSER.parse("DELETE FROM orders WHERE id = 1")
                .statements().get(0).unscopedModifiedTables()).isEmpty();
    }

    // ---- 5. Security P0 #6 (AST): PostgreSQL COPY TO / COPY FROM ----

    @Test
    void postgresCopyToAndCopyFromAreAnalysedProperly() {
        StatementInfo copyTo = PG_PARSER.parse("COPY customers TO STDOUT").statements().get(0);
        assertThat(copyTo.tables()).contains("customers");
        assertThat(copyTo.selectsAllColumns()).isTrue();
        assertThat(copyTo.effects().readsData()).isTrue();
        assertThat(copyTo.hasReturning()).isTrue();
        assertThat(copyTo.scopes()).anySatisfy(s -> {
            assertThat(s.kind()).isEqualTo(StatementKind.SELECT);
            assertThat(s.tables()).contains("customers");
        });

        StatementInfo copyToCols = PG_PARSER.parse("COPY customers (id, cccd) TO STDOUT").statements().get(0);
        assertThat(copyToCols.tables()).contains("customers");
        assertThat(copyToCols.columns()).contains(new ColumnRef("customers", "cccd"));
        assertThat(copyToCols.valueReturningColumns()).contains(new ColumnRef("customers", "cccd"));

        StatementInfo copyFrom = PG_PARSER.parse("COPY orders FROM STDIN").statements().get(0);
        assertThat(copyFrom.tables()).contains("orders");
        assertThat(copyFrom.modifiedTables()).contains("orders");
        assertThat(copyFrom.unscopedModifiedTables()).contains("orders");
    }

    // ---- 6. Security P0 #7: Multi-table DROP TABLE ----

    @Test
    void multiTableDropRecordsEveryDroppedTable() {
        StatementInfo drop = PG_PARSER.parse("DROP TABLE other_tbl, public.ledger_entries, orders")
                .statements().get(0);
        assertThat(drop.tables()).contains("other_tbl", "public.ledger_entries", "orders");
        assertThat(drop.modifiedTables()).contains("other_tbl", "public.ledger_entries", "orders");
        assertThat(drop.unscopedModifiedTables()).contains("other_tbl", "public.ledger_entries", "orders");
    }

    // ---- 7. Security P0 #8 (AST): Fail-closed valueReturningColumns & hasReturning ----

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT FIRST_VALUE(cccd) OVER (PARTITION BY id) FROM customers",
            "SELECT LAG(cccd) OVER (ORDER BY id) FROM customers",
            "SELECT ARRAY[cccd] FROM customers",
            "SELECT TRIM(cccd) FROM customers",
            "SELECT OVERLAY(cccd PLACING '' FROM 1 FOR 0) FROM customers",
            "SELECT SUBSTRING(cccd FROM 1 FOR 20) FROM customers",
            "SELECT COUNT(DISTINCT cccd) FROM customers",
            "SELECT COUNT(*) FILTER (WHERE cccd LIKE '0%') FROM customers",
            "SELECT SUM(1) FILTER (WHERE cccd LIKE '0%') FROM customers",
            "SELECT id FROM customers WHERE cccd LIKE '0%'",
            "SELECT id FROM customers ORDER BY cccd",
            "SELECT COUNT(*) FROM customers GROUP BY cccd",
            "SELECT id FROM customers GROUP BY id, cccd HAVING cccd LIKE '0%'"
    })
    void valueReturningColumnsCapturesWindowArrayTrimOverlaySubstringFilterDistinctAndOracles(String sql) {
        StatementInfo stmt = PG_PARSER.parse(sql).statements().get(0);
        assertThat(stmt.valueReturningColumns())
                .as(sql)
                .anySatisfy(ref -> assertThat(ref.column()).isEqualToIgnoringCase("cccd"));
    }

    @Test
    void valueReturningColumnsExcludesOnlyPlainCountAndPlainIsNullAndSupportsDmlReturning() {
        StatementInfo countOnly = PG_PARSER.parse(
                "SELECT COUNT(cccd) FROM customers WHERE cccd IS NOT NULL").statements().get(0);
        assertThat(countOnly.valueReturningColumns()).isEmpty();
        assertThat(countOnly.hasReturning()).isFalse();

        StatementInfo nullCheckOnly = PG_PARSER.parse(
                "SELECT id FROM customers WHERE cccd IS NULL").statements().get(0);
        assertThat(nullCheckOnly.valueReturningColumns())
                .noneMatch(ref -> ref.column().equalsIgnoreCase("cccd"));

        StatementInfo updateRet = PG_PARSER.parse(
                "UPDATE customers SET full_name = full_name RETURNING id, cccd").statements().get(0);
        assertThat(updateRet.hasReturning()).isTrue();
        assertThat(updateRet.valueReturningColumns())
                .anySatisfy(ref -> assertThat(ref.column()).isEqualToIgnoringCase("cccd"));
    }

    // ---- 8. Security P0 #9 (AST): Strict atomic delta & conjunctiveLowerBoundColumns ----

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE wallets SET balance = balance - balance + ? WHERE id = ? AND balance >= 0",
            "UPDATE wallets SET balance = 0 * balance + 1000000 WHERE id = 1 AND balance >= 0",
            "UPDATE wallets SET balance = COALESCE(?, balance) WHERE id = ? AND balance >= 0",
            "UPDATE wallets w SET balance = src.balance FROM staging src WHERE w.id = src.id AND w.balance >= 0",
            "UPDATE wallets w SET balance = src.balance - ? FROM staging src WHERE w.id = src.id AND w.balance >= ?",
            "UPDATE wallets SET balance = ? - balance WHERE id = ? AND balance >= ?",
            "UPDATE wallets SET balance = balance - (SELECT balance FROM wallets WHERE id = 2) WHERE id = 1 AND balance >= 0"
    })
    void tautologicalAndCrossTableBalanceUpdatesAreRejectedFromSelfReferencingUpdateColumns(String sql) {
        StatementInfo stmt = PG_PARSER.parse(sql).statements().get(0);
        QueryScopeInfo scope = stmt.scopes().stream()
                .filter(s -> s.kind() == StatementKind.UPDATE)
                .findFirst().orElseThrow();
        assertThat(scope.selfReferencingUpdateColumns()).as(sql).isEmpty();
    }

    @Test
    void strictAtomicDeltaAndConjunctiveLowerBoundColumnsWorkAccurately() {
        StatementInfo validDebit = PG_PARSER.parse(
                "UPDATE wallets w SET balance = w.balance - ? WHERE w.id = ? AND w.balance >= ?")
                .statements().get(0);
        QueryScopeInfo validScope = validDebit.scopes().get(0);
        assertThat(validScope.selfReferencingUpdateColumns()).contains(new ColumnRef("w", "balance"));
        assertThat(validScope.conjunctiveLowerBoundColumns()).contains(new ColumnRef("w", "balance"));

        // Wrong-direction bound (<=) is NOT a lower bound
        StatementInfo wrongDir = PG_PARSER.parse(
                "UPDATE wallets SET balance = balance - 1000000 WHERE id = 1 AND balance <= 999999999")
                .statements().get(0);
        assertThat(wrongDir.scopes().get(0).conjunctiveLowerBoundColumns()).isEmpty();

        // Insufficient literal bound (balance >= 0 on - 1000000 debit) is NOT accepted as lower bound
        StatementInfo insufficientBound = PG_PARSER.parse(
                "UPDATE wallets SET balance = balance - 1000000 WHERE id = 1 AND balance >= 0")
                .statements().get(0);
        assertThat(insufficientBound.scopes().get(0).conjunctiveLowerBoundColumns()).isEmpty();

        // Negative literal bound (balance >= -100) is NOT accepted as lower bound
        StatementInfo negativeBound = PG_PARSER.parse(
                "UPDATE wallets SET balance = balance - ? WHERE id = 1 AND balance >= -100")
                .statements().get(0);
        assertThat(negativeBound.scopes().get(0).conjunctiveLowerBoundColumns()).isEmpty();

        // Credit with balance >= 0 IS accepted
        StatementInfo validCredit = PG_PARSER.parse(
                "UPDATE wallets SET balance = balance + 100 WHERE id = 1 AND balance >= 0")
                .statements().get(0);
        assertThat(validCredit.scopes().get(0).selfReferencingUpdateColumns())
                .contains(new ColumnRef("wallets", "balance"));
        assertThat(validCredit.scopes().get(0).conjunctiveLowerBoundColumns())
                .contains(new ColumnRef("wallets", "balance"));

        // Upsert & MERGE record updateTargetColumns without selfReferencingUpdateColumns
        StatementInfo upsert = PG_PARSER.parse(
                "INSERT INTO wallets (id, balance) VALUES (1, 999999) "
                        + "ON CONFLICT (id) DO UPDATE SET balance = 999999").statements().get(0);
        assertThat(upsert.scopes().get(0).updateTargetColumns()).contains(new ColumnRef("wallets", "balance"));
        assertThat(upsert.scopes().get(0).selfReferencingUpdateColumns()).isEmpty();
    }

    // ---- 9. Security P0 #10: Dialect awareness, /*! / /*+ fail-closed, INTO OUTFILE/DUMPFILE ----

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT id FROM users /*!50000 UNION SELECT password_hash FROM secret_table */",
            "SELECT 1 /*!50000 INTO OUTFILE '/tmp/pwn' */",
            "SELECT 1 /*!50000 FOR UPDATE */",
            "SELECT /*+ SET_VAR(sql_mode='') */ 1",
            "DELETE FROM users WHERE id = 1 /*!50000 OR 1=1 */",
            "SELECT 'a\\''; DROP TABLE users; --'"
    })
    void mysqlAndGenericDialectsFailClosedOnExecutableCommentsAndBackslashSmuggling(String sql) {
        RuleEngine mysqlEngine = engine(
                ParserConfig.defaults().withDialectKey("mysql"),
                new ReadOnlyGuardRule(),
                new MultiStatementRule(false));
        assertThat(mysqlEngine.evaluate(sql).allowed()).as("mysql: " + sql).isFalse();

        RuleEngine genericEngine = engine(
                ParserConfig.defaults().withDialect(GenericSqlDialect.INSTANCE),
                new ReadOnlyGuardRule(),
                new MultiStatementRule(false));
        assertThat(genericEngine.evaluate(sql).allowed()).as("generic: " + sql).isFalse();
    }

    @Test
    void mysqlSelectIntoOutfileAndDumpfileMarkMayModifyDataAndBlockReadOnlyGuard() {
        RuleEngine ro = pgEngine(new ReadOnlyGuardRule());
        for (String sql : List.of(
                "SELECT 1 INTO OUTFILE '/tmp/pwn'",
                "SELECT 1 INTO DUMPFILE '/tmp/pwn'")) {
            StatementInfo stmt = PG_PARSER.parse(sql).statements().get(0);
            assertThat(stmt.effects().mayModifyData()).as(sql).isTrue();
            assertThat(ro.evaluate(sql).allowed()).as(sql).isFalse();
        }
        // Safe literal containing /*! inside single quotes still parses on generic dialect
        RuleEngine generic = engine(
                ParserConfig.defaults().withDialect(GenericSqlDialect.INSTANCE),
                new ReadOnlyGuardRule());
        assertThat(generic.evaluate("SELECT '/*!50000 literal text */' FROM users").allowed()).isTrue();
    }

    // ---- 10. Security P0 #11: Shared bounded daemon executor & never caching TIMEOUT ----

    @Test
    void cachingSqlParserNeverCachesTimeoutAndBackendUsesBoundedDaemonPool() {
        AtomicInteger calls = new AtomicInteger();
        SqlParserBackend transientTimeoutBackend = new SqlParserBackend() {
            @Override
            public String name() {
                return "timeout-stub";
            }

            @Override
            public SqlStatementInfo parseUncached(String sql, String fp, ParserConfig cfg) {
                if (calls.incrementAndGet() == 1) {
                    return SqlStatementInfo.failed(ParseStatus.TIMEOUT, "transient timeout", fp);
                }
                return new SqlStatementInfo(ParseStatus.OK, List.of(
                        new StatementInfo(StatementKind.SELECT, Set.of("users"), false, false, false,
                                new Effects(true, true, false, false, false, false, false, Set.of()))),
                        null, false, fp);
            }
        };
        CachingSqlParser parser = CachingSqlParser.create(ParserConfig.defaults(), transientTimeoutBackend);

        SqlStatementInfo first = parser.parse("SELECT id FROM users");
        assertThat(first.status()).isEqualTo(ParseStatus.TIMEOUT);

        // Second call MUST re-parse (not serve poisoned cached TIMEOUT)
        SqlStatementInfo second = parser.parse("SELECT id FROM users");
        assertThat(second.status()).isEqualTo(ParseStatus.OK);
        assertThat(calls.get()).isEqualTo(2);

        // Third call hits the cached OK result
        SqlStatementInfo third = parser.parse("SELECT id FROM users");
        assertThat(third.status()).isEqualTo(ParseStatus.OK);
        assertThat(calls.get()).isEqualTo(2);

        // Unique unparseable misses reuse shared bounded daemon pool (no per-miss thread explosion)
        int beforeThreads = Thread.activeCount();
        for (int i = 0; i < 30; i++) {
            assertThat(PG_PARSER.parse("SELECT ??? /* miss_" + i + " */ FROM (((").parsed()).isFalse();
        }
        int afterThreads = Thread.activeCount();
        assertThat(afterThreads - beforeThreads).isLessThanOrEqualTo(16);
        assertThat(Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith("dboptz-sql-parser-"))
                .allMatch(Thread::isDaemon)).isTrue();
    }

    // ---- 11. Security P1 #12: WriteWithoutWhereRule TRUNCATE, MERGE & extended tautologies ----

    @ParameterizedTest
    @ValueSource(strings = {
            "TRUNCATE users",
            "MERGE INTO users u USING users s ON u.id = s.id WHEN MATCHED THEN DELETE",
            "MERGE INTO users u USING (SELECT 1) s ON true WHEN MATCHED THEN UPDATE SET active = false",
            "DELETE FROM users WHERE id = id",
            "DELETE FROM users WHERE -1 = -1",
            "DELETE FROM users WHERE NOT (1 > 2)",
            "DELETE FROM users WHERE 1 IN (1)",
            "DELETE FROM users WHERE 1 BETWEEN 0 AND 2",
            "DELETE FROM users WHERE 'a' LIKE 'a'",
            "DELETE FROM users WHERE 1 IS NOT DISTINCT FROM 1",
            "DELETE FROM users WHERE EXISTS (SELECT 1)",
            "DELETE FROM users WHERE CASE WHEN 1 = 1 THEN true END"
    })
    void writeWithoutWhereBlocksTruncateUnselectiveMergeAndExtendedTautologies(String sql) {
        RuleEngine engine = pgEngine(new WriteWithoutWhereRule());
        Outcome outcome = engine.evaluate(sql);
        assertThat(outcome.allowed()).as(sql).isFalse();
        assertThat(outcome.violation().getRuleId()).isEqualTo("GUARD_WRITE_WITHOUT_WHERE");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "MERGE INTO users u USING staging s ON u.id = s.id AND u.id = 42 WHEN MATCHED THEN UPDATE SET active = false",
            "MERGE INTO users u USING staging s ON u.id = s.id WHEN MATCHED AND u.status = 'expired' THEN DELETE",
            "MERGE INTO users u USING (VALUES (1)) AS s(id) ON u.id = s.id WHEN MATCHED THEN UPDATE SET active = false"
    })
    void writeWithoutWhereAllowsSelectiveMerge(String sql) {
        RuleEngine engine = pgEngine(new WriteWithoutWhereRule());
        assertThat(engine.evaluate(sql).allowed()).as(sql).isTrue();
    }

    // ---- 12. Security P1 #18 (AST): hasDynamicOrUnboundedOffset ----

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT id FROM vw_sales LIMIT 10 OFFSET 1000000 + 0",
            "SELECT id FROM vw_sales LIMIT 10 OFFSET (50000)",
            "SELECT id FROM vw_sales LIMIT 10 OFFSET 50000::bigint",
            "SELECT id FROM vw_sales LIMIT 10 OFFSET :off",
            "SELECT id FROM customers LIMIT 10 OFFSET (SELECT 50000)"
    })
    void dynamicOrExpressionOffsetSetsHasDynamicOrUnboundedOffset(String sql) {
        QueryComplexity complexity = PG_PARSER.parse(sql).statements().get(0).complexity();
        assertThat(complexity.hasDynamicOrUnboundedOffset()).as(sql).isTrue();
    }

    @Test
    void literalAndIndexedParamOffsetDoNotSetDynamicOffsetFlag() {
        assertThat(PG_PARSER.parse("SELECT id FROM vw_sales LIMIT 10 OFFSET 50")
                .statements().get(0).complexity().hasDynamicOrUnboundedOffset()).isFalse();
        assertThat(PG_PARSER.parse("SELECT id FROM vw_sales LIMIT 10 OFFSET ?")
                .statements().get(0).complexity().hasDynamicOrUnboundedOffset()).isFalse();
    }

    // ---- 13 & 15. Security P1 #19 + Perf P1 #3: IndexMetadata.partial & TableMetadata precomputed tags ----

    @Test
    void tableMetadataRejectsPartialAndExpressionUniqueIndexesAndPrecomputesColumnTags() {
        IndexMetadata partialUnique = new IndexMetadata(
                "uq_active_email", "btree", List.of("email"), Set.of(), true, false, true);
        IndexMetadata exprCompositeUnique = new IndexMetadata(
                "uq_tenant_lower_name", "btree", List.of("tenant_id"), Set.of("lower(full_name)"), true, false, false);
        IndexMetadata fullUnique = new IndexMetadata(
                "uq_id", "btree", List.of("id"), Set.of(), true, true); // 6-arg compat ctor -> partial=false

        assertThat(partialUnique.partial()).isTrue();
        assertThat(fullUnique.partial()).isFalse();

        TableMetadata table = new TableMetadata(
                "public",
                "customers",
                Map.of(
                        "id", new ColumnMetadata("id", "bigint", false),
                        "email", new ColumnMetadata("email", "text", false, SemanticTagParser.parse("@dboptz:pii")),
                        "tenant_id", new ColumnMetadata("tenant_id", "bigint", false)),
                List.of("id", "email", "tenant_id"),
                List.of(partialUnique, exprCompositeUnique, fullUnique));

        assertThat(table.hasUniqueOrPrimaryKeyCoveredBy(Set.of("email"))).isFalse();
        assertThat(table.hasUniqueOrPrimaryKeyCoveredBy(Set.of("tenant_id"))).isFalse();
        assertThat(table.hasUniqueOrPrimaryKeyCoveredBy(Set.of("id"))).isTrue();

        assertThat(table.hasTaggedColumns()).isTrue();
        assertThat(table.taggedColumnNames()).containsExactly("email");
        assertThat(table.hasColumnWithSemanticTag("pii")).isTrue();
        assertThat(table.hasColumnWithSemanticTag("PII")).isTrue();
        assertThat(table.hasColumnWithSemanticTag("balance")).isFalse();
        assertThat(table.columnsWithSemanticTag("pii")).containsExactly("email");

        TableMetadata untagged = new TableMetadata(
                "public", "orders", Map.of("id", new ColumnMetadata("id", "bigint", false)), List.of());
        assertThat(untagged.hasTaggedColumns()).isFalse();
        assertThat(untagged.taggedColumnNames()).isEmpty();
    }

    // ---- 14. Security P1 #20: INSERT INTO t (c1, c2) SELECT ... ClassCastException fix ----

    @Test
    void insertWithExplicitColumnsAndSelectDoesNotThrowClassCastException() {
        SqlStatementInfo info = PG_PARSER.parse(
                "INSERT INTO orders (id, tenant_id) SELECT id, tenant_id FROM staging");
        assertThat(info.parsed()).isTrue();
        assertThat(info.statements()).hasSize(1);
        StatementInfo stmt = info.statements().get(0);
        assertThat(stmt.kind()).isEqualTo(StatementKind.INSERT);
        assertThat(stmt.scopes()).anySatisfy(s -> {
            assertThat(s.kind()).isEqualTo(StatementKind.INSERT);
            assertThat(s.hasExplicitInsertColumns()).isTrue();
            assertThat(s.insertTargetColumns()).containsExactlyInAnyOrder("id", "tenant_id");
        });
    }

    // ---- 16. Perf P1 #4 (Core): Outcome exposes parsed SqlStatementInfo ----

    @Test
    void outcomeExposesParsedStatementInfoForCallerReuse() {
        RuntimeControl control = RuntimeControl.defaultControl(false);
        RuleEngine engine = new RuleEngine(
                PG_PARSER,
                new RuleRegistry(List.of(new WriteWithoutWhereRule())),
                new ModeResolver(Mode.ENFORCE, Map.of()),
                Clock.systemUTC(),
                control,
                SchemaMetadata.EMPTY,
                null);

        Outcome allowed = engine.evaluate("SELECT id FROM users WHERE id = 1");
        assertThat(allowed.allowed()).isTrue();
        assertThat(allowed.statementInfo()).isNotNull();
        assertThat(allowed.statementInfo().parsed()).isTrue();
        assertThat(allowed.statementInfo().statements().get(0).tables()).contains("users");

        Outcome blocked = engine.evaluate("DELETE FROM users");
        assertThat(blocked.allowed()).isFalse();
        assertThat(blocked.statementInfo()).isNotNull();

        // Bypass-all skips parsing so statementInfo is null
        OptzBypass.runUnchecked("test", () -> {
            Outcome bypassed = engine.evaluate("DELETE FROM users");
            assertThat(bypassed.allowed()).isTrue();
            assertThat(bypassed.statementInfo()).isNull();
        });

        // Backward-compatible 2-arg constructor defaults statementInfo to null
        Outcome compat = new Outcome(List.of(), null);
        assertThat(compat.statementInfo()).isNull();
    }
}
