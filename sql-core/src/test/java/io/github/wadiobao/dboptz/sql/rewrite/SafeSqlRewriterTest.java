package io.github.wadiobao.dboptz.sql.rewrite;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.api.rewrite.RewriteOptions;
import io.github.wadiobao.dboptz.sql.api.rewrite.RewriteResult;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SafeSqlRewriterTest {

    private final SafeSqlRewriter rewriter = new SafeSqlRewriter();

    private static SchemaMetadata schema() {
        Map<String, ColumnMetadata> userCols = new LinkedHashMap<>();
        userCols.put("id", new ColumnMetadata("id", "bigint", false));
        userCols.put("email", new ColumnMetadata("email", "text", false));
        userCols.put("nickname", new ColumnMetadata("nickname", "text", true));
        TableMetadata users = new TableMetadata(
                "public", "users", userCols, List.of("id", "email", "nickname"), List.of());

        Map<String, ColumnMetadata> orderCols = new LinkedHashMap<>();
        orderCols.put("order_id", new ColumnMetadata("order_id", "bigint", false));
        orderCols.put("user_id", new ColumnMetadata("user_id", "bigint", false));
        orderCols.put("promo_user_id", new ColumnMetadata("promo_user_id", "bigint", true));
        TableMetadata orders = new TableMetadata(
                "public", "orders", orderCols, List.of("order_id", "user_id", "promo_user_id"), List.of());

        return (s, t) -> {
            if ("users".equalsIgnoreCase(t)) {
                return Optional.of(users);
            }
            if ("orders".equalsIgnoreCase(t)) {
                return Optional.of(orders);
            }
            return Optional.empty();
        };
    }

    @Test
    void expandsSelectStarPreservingColumnOrderAndJoinQualifiers() {
        RewriteResult single = rewriter.rewrite(
                "SELECT * FROM users WHERE id = 1", schema(), RewriteOptions.selectStarOnly());
        assertThat(single.rewritten()).isTrue();
        assertThat(single.appliedRewrites()).containsExactly(SafeSqlRewriter.REWRITE_SELECT_STAR);
        assertThat(single.sql()).isEqualToIgnoringCase("SELECT id, email, nickname FROM users WHERE id = 1");

        RewriteResult joined = rewriter.rewrite(
                "SELECT u.*, o.order_id FROM users u JOIN orders o ON o.user_id = u.id",
                schema(), RewriteOptions.selectStarOnly());
        assertThat(joined.rewritten()).isTrue();
        assertThat(joined.sql()).isEqualToIgnoringCase(
                "SELECT u.id, u.email, u.nickname, o.order_id FROM users u JOIN orders o ON o.user_id = u.id");
    }

    @Test
    void refusesSelectStarWhenMetadataMissingOrNaturalJoinUsed() {
        RewriteResult missing = rewriter.rewrite(
                "SELECT * FROM unknown_table", schema(), RewriteOptions.allSafe());
        assertThat(missing.rewritten()).isFalse();
        assertThat(missing.sql()).isEqualTo("SELECT * FROM unknown_table");

        RewriteResult natural = rewriter.rewrite(
                "SELECT * FROM users NATURAL JOIN orders", schema(), RewriteOptions.allSafe());
        assertThat(natural.rewritten()).isFalse();
        assertThat(natural.sql()).isEqualTo("SELECT * FROM users NATURAL JOIN orders");

        RewriteResult into = rewriter.rewrite(
                "SELECT * INTO backup_users FROM users", schema(), RewriteOptions.allSafe());
        assertThat(into.rewritten()).isFalse();

        RewriteResult grouped = rewriter.rewrite(
                "SELECT * FROM users GROUP BY id", schema(), RewriteOptions.allSafe());
        assertThat(grouped.rewritten()).isFalse();
    }

    @Test
    void rewritesNotInToNotExistsOnlyWhenBothColumnsAreNotNull() {
        // Both users.id and orders.user_id are NOT NULL -> provably safe
        RewriteResult safe = rewriter.rewrite(
                "SELECT id FROM users WHERE id NOT IN (SELECT user_id FROM orders)",
                schema(), RewriteOptions.allSafe());
        assertThat(safe.rewritten()).isTrue();
        assertThat(safe.appliedRewrites()).containsExactly(SafeSqlRewriter.REWRITE_NOT_IN_TO_NOT_EXISTS);
        assertThat(safe.sql().toUpperCase()).contains("NOT EXISTS");
        assertThat(safe.sql()).contains("orders.user_id = users.id");

        // orders.promo_user_id is NULLABLE -> MUST refuse rewrite to preserve NULL semantics!
        String nullableSql = "SELECT id FROM users WHERE id NOT IN (SELECT promo_user_id FROM orders)";
        RewriteResult refused = rewriter.rewrite(nullableSql, schema(), RewriteOptions.allSafe());
        assertThat(refused.rewritten()).isFalse();
        assertThat(refused.sql()).isEqualTo(nullableSql);
        assertThat(refused.skippedReason()).containsIgnoringCase("nullable");
    }

    @Test
    void refusesRewriteWhenSubqueryAndOuterQualifiersCollide() {
        String sql = "SELECT id FROM users WHERE id NOT IN (SELECT id FROM users)";
        RewriteResult res = rewriter.rewrite(sql, schema(), RewriteOptions.allSafe());
        assertThat(res.rewritten()).isFalse();
        assertThat(res.sql()).isEqualTo(sql);
    }

    @Test
    void collapsesOrChainToInWhenSameColumnAndSafeConstantsOrParams() {
        RewriteResult collapsed = rewriter.rewrite(
                "SELECT id FROM users WHERE status = 'NEW' OR status = 'PAID' OR status = 'SHIPPED'",
                SchemaMetadata.EMPTY, RewriteOptions.allSafe());
        assertThat(collapsed.rewritten()).isTrue();
        assertThat(collapsed.appliedRewrites()).containsExactly(SafeSqlRewriter.REWRITE_OR_CHAIN_TO_IN);
        assertThat(collapsed.sql()).containsIgnoringCase("status IN ('NEW', 'PAID', 'SHIPPED')");

        RewriteResult params = rewriter.rewrite(
                "SELECT id FROM users WHERE id = ? OR id = ? OR id = ?",
                SchemaMetadata.EMPTY, RewriteOptions.allSafe());
        assertThat(params.rewritten()).isTrue();
        assertThat(params.sql()).containsIgnoringCase("id IN (?, ?, ?)");

        // Different columns -> must NOT collapse
        String mixedCols = "SELECT id FROM users WHERE id = 1 OR email = 'a@b.com'";
        RewriteResult refusedMixed = rewriter.rewrite(mixedCols, SchemaMetadata.EMPTY, RewriteOptions.allSafe());
        assertThat(refusedMixed.rewritten()).isFalse();
        assertThat(refusedMixed.sql()).isEqualTo(mixedCols);
    }

    @Test
    void stripsRedundantSubqueryOrderByWhilePreservingLimitDistinctOnAndOrderSensitiveAggregates() {
        RewriteResult fromSub = rewriter.rewrite(
                "SELECT s.id FROM (SELECT id FROM users ORDER BY email DESC) s",
                SchemaMetadata.EMPTY, RewriteOptions.allSafe());
        assertThat(fromSub.rewritten()).isTrue();
        assertThat(fromSub.appliedRewrites()).containsExactly(SafeSqlRewriter.REWRITE_REDUNDANT_SUBQUERY_ORDER_BY);
        assertThat(fromSub.sql().toUpperCase()).doesNotContain("ORDER BY");

        RewriteResult inSub = rewriter.rewrite(
                "SELECT id FROM users WHERE id IN (SELECT user_id FROM orders ORDER BY order_id DESC)",
                SchemaMetadata.EMPTY, RewriteOptions.allSafe());
        assertThat(inSub.rewritten()).isTrue();
        assertThat(inSub.sql().toUpperCase()).doesNotContain("ORDER BY");

        // Subquery with LIMIT depends on ORDER BY -> MUST preserve
        String withLimit = "SELECT s.id FROM (SELECT id FROM users ORDER BY id DESC LIMIT 10) s";
        assertThat(rewriter.rewrite(withLimit, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten()).isFalse();

        // Subquery with DISTINCT ON depends on ORDER BY -> MUST preserve
        String withDistinctOn = "SELECT s.id FROM (SELECT DISTINCT ON (email) id FROM users ORDER BY email, id DESC) s";
        assertThat(rewriter.rewrite(withDistinctOn, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten())
                .isFalse();

        // Outer PostgreSQL string_agg relies on FROM subquery ORDER BY -> MUST preserve
        String withStringAgg = "SELECT string_agg(s.email, ',') FROM (SELECT email FROM users ORDER BY id) s";
        assertThat(rewriter.rewrite(withStringAgg, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten())
                .isFalse();
    }

    private static SchemaMetadata richSchema() {
        Map<String, ColumnMetadata> userCols = new LinkedHashMap<>();
        userCols.put("id", new ColumnMetadata("id", "bigint", false));
        userCols.put("email", new ColumnMetadata("email", "text", false));
        userCols.put("nickname", new ColumnMetadata("nickname", "text", true));
        userCols.put("external_code", new ColumnMetadata("external_code", "varchar", false));
        userCols.put("nullable_unique", new ColumnMetadata("nullable_unique", "text", true));
        userCols.put("nullable_nnd", new ColumnMetadata("nullable_nnd", "text", true));
        userCols.put("birth_date", new ColumnMetadata("birth_date", "date", true));
        userCols.put("local_ts", new ColumnMetadata("local_ts", "timestamp without time zone", false));
        userCols.put("created_at", new ColumnMetadata("created_at", "timestamp with time zone", false));
        List<IndexMetadata> userIndexes = List.of(
                new IndexMetadata("users_pkey", "btree", List.of("id"), Set.of(), true, true),
                new IndexMetadata("users_ext_uq", "btree", List.of("external_code"), Set.of(), true, false),
                new IndexMetadata("users_nuq", "btree", List.of("nullable_unique"), Set.of(), true, false, false),
                new IndexMetadata("users_nnd_uq", "btree", List.of("nullable_nnd"), Set.of(),
                        true, false, false, List.of(), true, List.of(), List.of()));
        TableMetadata users = new TableMetadata(
                "public", "users", userCols, new java.util.ArrayList<>(userCols.keySet()), userIndexes);

        Map<String, ColumnMetadata> orderCols = new LinkedHashMap<>();
        orderCols.put("order_id", new ColumnMetadata("order_id", "bigint", false));
        orderCols.put("user_id", new ColumnMetadata("user_id", "bigint", false));
        orderCols.put("status", new ColumnMetadata("status", "text", false));
        orderCols.put("promo_user_id", new ColumnMetadata("promo_user_id", "bigint", true));
        orderCols.put("fixed_code", new ColumnMetadata("fixed_code", "bpchar", false));
        List<IndexMetadata> orderIndexes = List.of(
                new IndexMetadata("orders_pkey", "btree", List.of("order_id"), Set.of(), true, true));
        TableMetadata orders = new TableMetadata(
                "public", "orders", orderCols, new java.util.ArrayList<>(orderCols.keySet()), orderIndexes);

        return (s, t) -> {
            if ("users".equalsIgnoreCase(t)) {
                return Optional.of(users);
            }
            if ("orders".equalsIgnoreCase(t)) {
                return Optional.of(orders);
            }
            return Optional.empty();
        };
    }

    @Test
    void rewritesScalarCountToExistsAndRefusesGroupByNullableOrNonZeroComparisons() {
        RewriteResult gtZero = rewriter.rewrite(
                "SELECT u.id FROM users u WHERE (SELECT COUNT(*) FROM orders o WHERE o.user_id = u.id) > 0",
                SchemaMetadata.EMPTY, RewriteOptions.allSafe());
        assertThat(gtZero.rewritten()).isTrue();
        assertThat(gtZero.appliedRewrites()).containsExactly(SafeSqlRewriter.REWRITE_SCALAR_COUNT_TO_EXISTS);
        assertThat(gtZero.sql().toUpperCase()).contains("EXISTS (SELECT 1 FROM ORDERS");

        RewriteResult eqZero = rewriter.rewrite(
                "SELECT u.id FROM users u WHERE (SELECT COUNT(1) FROM orders o WHERE o.user_id = u.id) = 0",
                SchemaMetadata.EMPTY, RewriteOptions.allSafe());
        assertThat(eqZero.rewritten()).isTrue();
        assertThat(eqZero.sql().toUpperCase()).contains("NOT EXISTS (SELECT 1 FROM ORDERS");

        RewriteResult reversed = rewriter.rewrite(
                "SELECT u.id FROM users u WHERE 1 <= (SELECT COUNT(*) FROM orders o WHERE o.user_id = u.id)",
                SchemaMetadata.EMPTY, RewriteOptions.allSafe());
        assertThat(reversed.rewritten()).isTrue();
        assertThat(reversed.sql().toUpperCase()).contains("EXISTS (SELECT 1 FROM ORDERS");

        // Refusal 1: GROUP BY inside scalar COUNT subquery
        String withGroupBy = "SELECT u.id FROM users u WHERE (SELECT COUNT(*) FROM orders o WHERE o.user_id = u.id GROUP BY o.status) > 0";
        assertThat(rewriter.rewrite(withGroupBy, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 2: COUNT(nullable_col) is NOT equivalent to EXISTS
        String countCol = "SELECT u.id FROM users u WHERE (SELECT COUNT(o.promo_user_id) FROM orders o WHERE o.user_id = u.id) > 0";
        assertThat(rewriter.rewrite(countCol, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 3: COUNT(*) > 1 is NOT equivalent to EXISTS
        String gtOne = "SELECT u.id FROM users u WHERE (SELECT COUNT(*) FROM orders o WHERE o.user_id = u.id) > 1";
        assertThat(rewriter.rewrite(gtOne, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 4: COUNT(*) FILTER (WHERE ...)
        String filtered = "SELECT u.id FROM users u WHERE (SELECT COUNT(*) FILTER (WHERE o.status = 'PAID') FROM orders o WHERE o.user_id = u.id) > 0";
        assertThat(rewriter.rewrite(filtered, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten()).isFalse();
    }

    @Test
    void eliminatesCoalesceOnNotNullColumnsWhileProtectingOuterJoinNullableAndJdbcParams() {
        RewriteResult inWhere = rewriter.rewrite(
                "SELECT u.id FROM users u WHERE COALESCE(u.email, 'none') = 'a@example.com'",
                richSchema(), RewriteOptions.allSafe());
        assertThat(inWhere.rewritten()).isTrue();
        assertThat(inWhere.appliedRewrites()).containsExactly(SafeSqlRewriter.REWRITE_COALESCE_NOT_NULL_ELIMINATION);
        assertThat(inWhere.sql()).doesNotContainIgnoringCase("COALESCE");
        assertThat(inWhere.sql()).contains("u.email = 'a@example.com'");

        RewriteResult aliasedSelect = rewriter.rewrite(
                "SELECT COALESCE(u.email, 'none') AS email FROM users u",
                richSchema(), RewriteOptions.allSafe());
        assertThat(aliasedSelect.rewritten()).isTrue();
        assertThat(aliasedSelect.sql()).containsIgnoringCase("SELECT u.email AS email");

        // Non-nullable LEFT side of a LEFT JOIN is still NOT NULL
        RewriteResult leftSideOfLeftJoin = rewriter.rewrite(
                "SELECT u.id FROM users u LEFT JOIN orders o ON o.user_id = u.id WHERE COALESCE(u.email, '') = 'a'",
                richSchema(), RewriteOptions.allSafe());
        assertThat(leftSideOfLeftJoin.rewritten()).isTrue();
        assertThat(leftSideOfLeftJoin.appliedRewrites())
                .containsExactly(SafeSqlRewriter.REWRITE_COALESCE_NOT_NULL_ELIMINATION);

        // Refusal 1: Nullable column
        String nullable = "SELECT u.id FROM users u WHERE COALESCE(u.nickname, 'anon') = 'anon'";
        assertThat(rewriter.rewrite(nullable, richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 2: Nullable RIGHT side of LEFT JOIN (even though orders.order_id is NOT NULL!)
        String rightSideOfLeftJoin = "SELECT u.id, COALESCE(o.order_id, 0) AS oid FROM users u LEFT JOIN orders o ON o.user_id = u.id";
        assertThat(rewriter.rewrite(rightSideOfLeftJoin, richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 3: Fallback contains JDBC '?' parameter (removing would break PreparedStatement binding!)
        String withParam = "SELECT u.id FROM users u WHERE COALESCE(u.email, ?) = ?";
        assertThat(rewriter.rewrite(withParam, richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 4: Type-widening fallback (bigint + double -> numeric in PG)
        String typeWidening = "SELECT COALESCE(u.id, 0.5) AS val FROM users u";
        assertThat(rewriter.rewrite(typeWidening, richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 5: Bare unaliased SELECT COALESCE(...) preserves PostgreSQL column label 'coalesce'
        String unaliased = "SELECT COALESCE(u.email, 'none') FROM users u";
        assertThat(rewriter.rewrite(unaliased, richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 6: ROLLUP can synthesize NULLs on NOT NULL columns
        String rollup = "SELECT COALESCE(u.email, 'TOTAL') AS email, COUNT(*) FROM users u GROUP BY ROLLUP(u.email)";
        assertThat(rewriter.rewrite(rollup, richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();
    }

    @Test
    void rewritesSargableDateFuncOnlyOnDateAndTimestampWithoutTimeZoneNeverTimestamptz() {
        RewriteResult extractYearDate = rewriter.rewrite(
                "SELECT id FROM users WHERE EXTRACT(YEAR FROM birth_date) = 2026",
                richSchema(), RewriteOptions.allSafe());
        assertThat(extractYearDate.rewritten()).isTrue();
        assertThat(extractYearDate.appliedRewrites()).containsExactly(SafeSqlRewriter.REWRITE_SARGABLE_DATE_FUNC);
        assertThat(extractYearDate.sql()).contains("birth_date >= DATE '2026-01-01'");
        assertThat(extractYearDate.sql()).contains("birth_date < DATE '2027-01-01'");

        RewriteResult dateTruncDayTs = rewriter.rewrite(
                "SELECT id FROM users WHERE DATE_TRUNC('day', local_ts) = TIMESTAMP '2026-03-15 00:00:00'",
                richSchema(), RewriteOptions.allSafe());
        assertThat(dateTruncDayTs.rewritten()).isTrue();
        assertThat(dateTruncDayTs.sql()).contains("local_ts >= TIMESTAMP '2026-03-15 00:00:00'");
        assertThat(dateTruncDayTs.sql()).contains("local_ts < TIMESTAMP '2026-03-16 00:00:00'");

        RewriteResult dateTruncMonthTs = rewriter.rewrite(
                "SELECT id FROM users WHERE DATE_TRUNC('month', local_ts) = '2026-02-01'",
                richSchema(), RewriteOptions.allSafe());
        assertThat(dateTruncMonthTs.rewritten()).isTrue();
        assertThat(dateTruncMonthTs.sql()).contains("local_ts >= TIMESTAMP '2026-02-01 00:00:00'");
        assertThat(dateTruncMonthTs.sql()).contains("local_ts < TIMESTAMP '2026-03-01 00:00:00'");

        // CRITICAL REFUSAL: timestamptz MUST NEVER be rewritten (session TimeZone / DST!)
        String tzExtract = "SELECT id FROM users WHERE EXTRACT(YEAR FROM created_at) = 2026";
        RewriteResult tzRes = rewriter.rewrite(tzExtract, richSchema(), RewriteOptions.allSafe());
        assertThat(tzRes.rewritten()).isFalse();
        assertThat(tzRes.sql()).isEqualTo(tzExtract);

        String tzTrunc = "SELECT id FROM users WHERE DATE_TRUNC('day', created_at) = '2026-03-15'";
        assertThat(rewriter.rewrite(tzTrunc, richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal: non-midnight timestamp literal with DATE_TRUNC('day', ...) is always false, not a day range
        String nonMidnight = "SELECT id FROM users WHERE DATE_TRUNC('day', local_ts) = TIMESTAMP '2026-03-15 12:30:00'";
        assertThat(rewriter.rewrite(nonMidnight, richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();
    }

    @Test
    void eliminatesRedundantDistinctWithPkNotNullUniqueNullsNotDistinctAnd1To1JoinChain() {
        RewriteResult pkDistinct = rewriter.rewrite(
                "SELECT DISTINCT id, email FROM users",
                richSchema(), RewriteOptions.allSafe());
        assertThat(pkDistinct.rewritten()).isTrue();
        assertThat(pkDistinct.appliedRewrites()).containsExactly(SafeSqlRewriter.REWRITE_REDUNDANT_DISTINCT);
        assertThat(pkDistinct.sql().toUpperCase()).doesNotContain("DISTINCT");

        RewriteResult notNullUnique = rewriter.rewrite(
                "SELECT DISTINCT external_code FROM users",
                richSchema(), RewriteOptions.allSafe());
        assertThat(notNullUnique.rewritten()).isTrue();

        RewriteResult nullsNotDistinct = rewriter.rewrite(
                "SELECT DISTINCT nullable_nnd FROM users",
                richSchema(), RewriteOptions.allSafe());
        assertThat(nullsNotDistinct.rewritten()).isTrue();

        // 1:1 / N:1 equi-join on right table's PK preserves uniqueness of left table's PK
        RewriteResult nTo1Join = rewriter.rewrite(
                "SELECT DISTINCT o.order_id, u.email FROM orders o INNER JOIN users u ON u.id = o.user_id",
                richSchema(), RewriteOptions.allSafe());
        assertThat(nTo1Join.rewritten()).isTrue();
        assertThat(nTo1Join.sql().toUpperCase()).doesNotContain("DISTINCT");

        // Refusal 1: Standard PostgreSQL UNIQUE NULLS DISTINCT on nullable column allows multiple NULLs!
        String nullableUnique = "SELECT DISTINCT nullable_unique FROM users";
        assertThat(rewriter.rewrite(nullableUnique, richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 2: 1:N join duplicates left PK rows when right join key is NOT unique!
        String oneToManyJoin = "SELECT DISTINCT u.id, o.status FROM users u INNER JOIN orders o ON o.user_id = u.id";
        assertThat(rewriter.rewrite(oneToManyJoin, richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 3: DISTINCT ON must never be eliminated
        String distinctOn = "SELECT DISTINCT ON (email) id, email FROM users ORDER BY email, id";
        assertThat(rewriter.rewrite(distinctOn, richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 4: Set-returning function expands rows
        String withSrf = "SELECT DISTINCT id, unnest(ARRAY[1, 2]) FROM users";
        assertThat(rewriter.rewrite(withSrf, richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();
    }

    @Test
    void rewritesDisjointUnionToUnionAllOnlyWhenBothIntraUniqueAndInterDisjoint() {
        // Method A: Constant discriminator + PK intra-branch uniqueness
        RewriteResult constDisc = rewriter.rewrite(
                "SELECT 'active' AS src, id FROM users UNION SELECT 'other' AS src, id FROM users",
                richSchema(), RewriteOptions.allSafe());
        assertThat(constDisc.rewritten()).isTrue();
        assertThat(constDisc.appliedRewrites()).containsExactly(SafeSqlRewriter.REWRITE_UNION_TO_UNION_ALL_DISJOINT);
        assertThat(constDisc.sql().toUpperCase()).contains("UNION ALL");

        // Method B2: Same table, PK projected, disjoint status equality predicates
        RewriteResult disjointSameTable = rewriter.rewrite(
                "SELECT order_id FROM orders WHERE status = 'NEW' UNION SELECT order_id FROM orders WHERE status = 'PAID'",
                richSchema(), RewriteOptions.allSafe());
        assertThat(disjointSameTable.rewritten()).isTrue();
        assertThat(disjointSameTable.sql().toUpperCase()).contains("UNION ALL");

        // Refusal 1: Inter-branch disjoint, BUT intra-branch NOT unique (multiple rows with status = 'NEW'!)
        String nonUniqueBranch = "SELECT status FROM orders WHERE status = 'NEW' UNION SELECT status FROM orders WHERE status = 'PAID'";
        assertThat(rewriter.rewrite(nonUniqueBranch, richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 2: SELECT DISTINCT non-PK column on disjoint source rows CAN overlap on the same user_id!
        String distinctNonPkOverlap = "SELECT DISTINCT user_id FROM orders WHERE status = 'NEW' "
                + "UNION SELECT DISTINCT user_id FROM orders WHERE status = 'PAID'";
        assertThat(rewriter.rewrite(distinctNonPkOverlap, richSchema(), RewriteOptions.allSafe()).rewritten())
                .isFalse();

        // Refusal 3: Overlapping predicates (not disjoint)
        String notDisjoint = "SELECT order_id FROM orders WHERE status = 'NEW' UNION SELECT order_id FROM orders WHERE user_id = 1";
        assertThat(rewriter.rewrite(notDisjoint, richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 4: Padded bpchar column ('a' == 'a ' in PG)
        String bpchar = "SELECT order_id FROM orders WHERE fixed_code = 'A' UNION SELECT order_id FROM orders WHERE fixed_code = 'A '";
        assertThat(rewriter.rewrite(bpchar, richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();
    }

    @Test
    void pushesDownLiteralHavingConjunctsToWhereAndRefusesGroupingSetsNoGroupByAndParams() {
        RewriteResult partialPush = rewriter.rewrite(
                "SELECT status, COUNT(*) FROM orders GROUP BY status HAVING status = 'PAID' AND COUNT(*) > 5",
                SchemaMetadata.EMPTY, RewriteOptions.allSafe());
        assertThat(partialPush.rewritten()).isTrue();
        assertThat(partialPush.appliedRewrites()).containsExactly(SafeSqlRewriter.REWRITE_HAVING_PUSHDOWN_TO_WHERE);
        assertThat(partialPush.sql()).containsIgnoringCase("WHERE status = 'PAID'");
        assertThat(partialPush.sql()).containsIgnoringCase("HAVING COUNT(*) > 5");

        // Wraps existing OR in WHERE with parentheses so precedence is preserved
        RewriteResult wrapsOrWhere = rewriter.rewrite(
                "SELECT status, COUNT(*) FROM orders WHERE user_id = 1 OR user_id = 2 GROUP BY status HAVING status = 'PAID'",
                SchemaMetadata.EMPTY, RewriteOptions.allSafe());
        assertThat(wrapsOrWhere.rewritten()).isTrue();
        assertThat(wrapsOrWhere.sql().toUpperCase()).doesNotContain("HAVING");
        assertThat(wrapsOrWhere.sql()).containsIgnoringCase("status = 'PAID'");

        // Refusal 1: No GROUP BY (empty-table semantics: HAVING 1=0 returns 0 rows, WHERE 1=0 returns 1 row!)
        String noGroupBy = "SELECT COUNT(*) FROM orders HAVING 1 = 0";
        assertThat(rewriter.rewrite(noGroupBy, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 2: GROUP BY ROLLUP / GROUPING SETS
        String rollup = "SELECT status, COUNT(*) FROM orders GROUP BY ROLLUP(status) HAVING status IS NOT NULL";
        assertThat(rewriter.rewrite(rollup, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten()).isFalse();

        String groupingSets = "SELECT status, COUNT(*) FROM orders GROUP BY GROUPING SETS ((status), ()) HAVING status IS NOT NULL";
        assertThat(rewriter.rewrite(groupingSets, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten())
                .isFalse();

        // Refusal 3: JDBC parameter '?' in HAVING must NOT move before earlier '?' placeholders
        String withParam = "SELECT status, COUNT(*) FROM orders WHERE user_id = ? GROUP BY status HAVING status = ?";
        assertThat(rewriter.rewrite(withParam, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten()).isFalse();
    }

    @Test
    void rewritesLeftJoinToInnerJoinOnlyOnStrictTopLevelNullRejectingWherePredicates() {
        RewriteResult strictEq = rewriter.rewrite(
                "SELECT u.id, o.order_id FROM users u LEFT JOIN orders o ON o.user_id = u.id WHERE o.status = 'PAID'",
                SchemaMetadata.EMPTY, RewriteOptions.allSafe());
        assertThat(strictEq.rewritten()).isTrue();
        assertThat(strictEq.appliedRewrites()).containsExactly(SafeSqlRewriter.REWRITE_LEFT_JOIN_TO_INNER_JOIN);
        assertThat(strictEq.sql().toUpperCase()).contains("INNER JOIN ORDERS");
        assertThat(strictEq.sql().toUpperCase()).doesNotContain("LEFT JOIN");

        RewriteResult isNotNull = rewriter.rewrite(
                "SELECT u.id FROM users u LEFT OUTER JOIN orders o ON o.user_id = u.id WHERE o.order_id IS NOT NULL",
                SchemaMetadata.EMPTY, RewriteOptions.allSafe());
        assertThat(isNotNull.rewritten()).isTrue();
        assertThat(isNotNull.sql().toUpperCase()).contains("INNER JOIN ORDERS");

        // Refusal 1: IS NULL keeps unmatched rows
        String isNull = "SELECT u.id FROM users u LEFT JOIN orders o ON o.user_id = u.id WHERE o.order_id IS NULL";
        assertThat(rewriter.rewrite(isNull, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 2: COALESCE is non-strict (keeps unmatched rows when fallback matches)
        String coalesce = "SELECT u.id FROM users u LEFT JOIN orders o ON o.user_id = u.id WHERE COALESCE(o.status, 'NONE') = 'NONE'";
        assertThat(rewriter.rewrite(coalesce, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 3: IS DISTINCT FROM is non-strict (NULL IS DISTINCT FROM 'PAID' is TRUE!)
        String isDistinct = "SELECT u.id FROM users u LEFT JOIN orders o ON o.user_id = u.id WHERE o.status IS DISTINCT FROM 'PAID'";
        assertThat(rewriter.rewrite(isDistinct, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten()).isFalse();

        // Refusal 4: Inside OR is NOT a top-level AND conjunct
        String inOr = "SELECT u.id FROM users u LEFT JOIN orders o ON o.user_id = u.id WHERE o.status = 'PAID' OR u.id = 1";
        assertThat(rewriter.rewrite(inOr, SchemaMetadata.EMPTY, RewriteOptions.allSafe()).rewritten()).isFalse();
    }

    @Test
    void auditRegressionsProtectHavingOrPrecedenceIntWideningDateTruncOnDateSubqueryInListAndDeepNesting() {
        // 1. HAVING single OR conjunct pushed into non-empty WHERE MUST be parenthesized (no precedence bug!)
        RewriteOptions havingOnly = new RewriteOptions(
                false, false, false, false,
                false, false, false, false, false, true, false);
        RewriteResult orPush = rewriter.rewrite(
                "SELECT status, COUNT(*) FROM orders WHERE user_id = 1 GROUP BY status HAVING status = 'PAID' OR status = 'NEW'",
                SchemaMetadata.EMPTY, havingOnly);
        assertThat(orPush.rewritten()).isTrue();
        assertThat(orPush.sql()).containsIgnoringCase("WHERE user_id = 1 AND (status = 'PAID' OR status = 'NEW')");

        // 2. COALESCE fallback widening integer/smallint -> bigint/integer MUST be refused
        Map<String, ColumnMetadata> numCols = new LinkedHashMap<>();
        numCols.put("small_v", new ColumnMetadata("small_v", "smallint", false));
        numCols.put("int_v", new ColumnMetadata("int_v", "integer", false));
        TableMetadata nums = new TableMetadata("public", "nums", numCols, List.of("small_v", "int_v"), List.of());
        SchemaMetadata numSchema = (s, t) -> "nums".equalsIgnoreCase(t) ? Optional.of(nums) : Optional.empty();

        assertThat(rewriter.rewrite(
                "SELECT COALESCE(int_v, 9999999999) AS v FROM nums", numSchema, RewriteOptions.allSafe()).rewritten())
                .isFalse();
        assertThat(rewriter.rewrite(
                "SELECT COALESCE(small_v, 50000) AS v FROM nums", numSchema, RewriteOptions.allSafe()).rewritten())
                .isFalse();
        assertThat(rewriter.rewrite(
                "SELECT COALESCE(int_v, 42) AS v FROM nums", numSchema, RewriteOptions.allSafe()).rewritten())
                .isTrue();
        assertThat(rewriter.rewrite(
                "SELECT COALESCE(small_v, 100) AS v FROM nums", numSchema, RewriteOptions.allSafe()).rewritten())
                .isTrue();

        // 3. DATE_TRUNC / DATE_PART on PostgreSQL `date` implicitly promotes to `timestamptz` -> MUST refuse
        assertThat(rewriter.rewrite(
                "SELECT id FROM users WHERE DATE_TRUNC('day', birth_date) = DATE '2026-03-15'",
                richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();
        assertThat(rewriter.rewrite(
                "SELECT id FROM users WHERE DATE_PART('year', birth_date) = 2026",
                richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();

        // 4. LEFT JOIN with double-parenthesized NOT IN ((SELECT ...)) must NOT be treated as null-rejecting
        String nestedNotInSub = "SELECT u.id FROM users u LEFT JOIN orders o ON o.user_id = u.id "
                + "WHERE o.user_id NOT IN ((SELECT id FROM users))";
        assertThat(rewriter.rewrite(nestedNotInSub, richSchema(), RewriteOptions.allSafe()).rewritten()).isFalse();

        // 5. Deeply nested expression fails safe without StackOverflowError
        StringBuilder deep = new StringBuilder("SELECT id FROM users WHERE ");
        for (int i = 0; i < 90; i++) {
            deep.append("(");
        }
        deep.append("id = 1");
        for (int i = 0; i < 90; i++) {
            deep.append(")");
        }
        RewriteResult deepRes = rewriter.rewrite(deep.toString(), richSchema(), RewriteOptions.allSafe());
        assertThat(deepRes).isNotNull();
    }

    @Test
    void dualAuditCriticalRegressionsPreventUnionCoercionSwappedKeysQuantifiedAllCoalesceGroupByAndHavingErrors() {
        Map<String, ColumnMetadata> cols = new LinkedHashMap<>();
        cols.put("id", new ColumnMetadata("id", "bigint", false));
        cols.put("other_id", new ColumnMetadata("other_id", "bigint", false));
        cols.put("ext_uuid", new ColumnMetadata("ext_uuid", "uuid", false));
        cols.put("amount", new ColumnMetadata("amount", "numeric", false));
        cols.put("score", new ColumnMetadata("score", "real", false));
        cols.put("active", new ColumnMetadata("active", "boolean", false));
        cols.put("status", new ColumnMetadata("status", "text", false));
        TableMetadata tbl = new TableMetadata(
                "public", "records", cols, List.copyOf(cols.keySet()),
                List.of(new IndexMetadata("records_pkey", "btree", List.of("id"), Set.of(), true, true)));
        SchemaMetadata schema = (s, t) -> "records".equalsIgnoreCase(t) ? Optional.of(tbl) : Optional.empty();

        // C1: UNION on UUID/numeric string literals that parse to identical PG values MUST NOT rewrite
        String uuidUnion = "SELECT id FROM records WHERE ext_uuid = 'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11' "
                + "UNION SELECT id FROM records WHERE ext_uuid = 'A0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11'";
        assertThat(rewriter.rewrite(uuidUnion, schema, RewriteOptions.allSafe()).rewritten()).isFalse();

        String numericStrUnion = "SELECT id FROM records WHERE amount = '10' "
                + "UNION SELECT id FROM records WHERE amount = '10.0'";
        assertThat(rewriter.rewrite(numericStrUnion, schema, RewriteOptions.allSafe()).rewritten()).isFalse();

        // C2: Method B2 with swapped column positions (id, other_id) vs (other_id, id) MUST NOT rewrite
        String swappedUnion = "SELECT id, other_id FROM records WHERE status = 'A' "
                + "UNION SELECT other_id, id FROM records WHERE status = 'B'";
        assertThat(rewriter.rewrite(swappedUnion, schema, RewriteOptions.allSafe()).rewritten()).isFalse();

        // C3: LEFT JOIN with vacuous universal quantification `<> ALL (...)` MUST NOT become INNER JOIN
        String leftJoinAllSub = "SELECT a.id FROM records a LEFT JOIN records b ON b.other_id = a.id "
                + "WHERE b.status <> ALL (SELECT status FROM records WHERE id = -1)";
        assertThat(rewriter.rewrite(leftJoinAllSub, schema, RewriteOptions.allSafe()).rewritten()).isFalse();

        String leftJoinAllArr = "SELECT a.id FROM records a LEFT JOIN records b ON b.other_id = a.id "
                + "WHERE b.status <> ALL (ARRAY['X'])";
        assertThat(rewriter.rewrite(leftJoinAllArr, schema, RewriteOptions.allSafe()).rewritten()).isFalse();

        // C4: COALESCE with GROUP BY / SELECT DISTINCT ORDER BY / parenthesized unaliased SELECT
        String coalesceGroupBy = "SELECT COALESCE(status, 'X') AS st, COUNT(*) FROM records GROUP BY COALESCE(status, 'X')";
        assertThat(rewriter.rewrite(coalesceGroupBy, schema, RewriteOptions.allSafe()).rewritten()).isFalse();

        String coalesceDistinctOrder = "SELECT DISTINCT COALESCE(status, 'X') FROM records ORDER BY COALESCE(status, 'X')";
        assertThat(rewriter.rewrite(coalesceDistinctOrder, schema, RewriteOptions.allSafe()).rewritten()).isFalse();

        String parenCoalesceLabel = "SELECT (COALESCE(status, 'X')) FROM records";
        assertThat(rewriter.rewrite(parenCoalesceLabel, schema, RewriteOptions.allSafe()).rewritten()).isFalse();

        // H1: COALESCE(real, 0.5) widens float4 -> float8 -> MUST refuse; boolean literal true -> safe
        assertThat(rewriter.rewrite(
                "SELECT COALESCE(score, 0.5) AS s FROM records", schema, RewriteOptions.allSafe()).rewritten())
                .isFalse();
        assertThat(rewriter.rewrite(
                "SELECT COALESCE(active, true) AS a FROM records", schema, RewriteOptions.allSafe()).rewritten())
                .isTrue();

        // H2: HAVING pushdown MUST reject CastExpression, Division, and Modulo
        RewriteOptions havingOnly = new RewriteOptions(
                false, false, false, false, false, false, false, false, false, true, false);
        assertThat(rewriter.rewrite(
                "SELECT status FROM records GROUP BY status HAVING status::int > 5",
                schema, havingOnly).rewritten()).isFalse();
        assertThat(rewriter.rewrite(
                "SELECT other_id FROM records GROUP BY other_id HAVING 100 / other_id > 1",
                schema, havingOnly).rewritten()).isFalse();
        assertThat(rewriter.rewrite(
                "SELECT other_id FROM records GROUP BY other_id HAVING 100 % other_id = 0",
                schema, havingOnly).rewritten()).isFalse();

        // L1: NOT IN subquery with FOR UPDATE must NOT rewrite
        assertThat(rewriter.rewrite(
                "SELECT a.id FROM records a WHERE a.other_id NOT IN (SELECT b.id FROM records b FOR UPDATE)",
                schema, RewriteOptions.allSafe()).rewritten()).isFalse();
    }
}
