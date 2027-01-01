package io.github.wadiobao.dboptz.sql.internal.parse;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.OrderByItem;
import io.github.wadiobao.dboptz.sql.api.ParamHints;
import io.github.wadiobao.dboptz.sql.api.QueryScopeInfo;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlStatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.api.parse.SqlStatementParser;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import io.github.wadiobao.dboptz.sql.rule.lint.FunctionOnIndexedColumnRule;
import io.github.wadiobao.dboptz.sql.rule.lint.ImplicitTypeCastRule;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class OptimizerIrExtractionTest {

    private final SqlStatementParser parser = CachingSqlParser.create(ParserConfig.defaults());

    @Test
    void extractsNonSargableArithmeticAndCastButIgnoresRhsParamMath() {
        SqlStatementInfo badArith = parser.parse("SELECT id FROM orders WHERE price + 10 > ?");
        QueryScopeInfo scope1 = badArith.statements().get(0).scopes().get(0);
        assertThat(scope1.nonSargableExprColumns())
                .anyMatch(r -> r.column().equals("price") && r.functionName().equals("+"));

        SqlStatementInfo badCast = parser.parse("SELECT id FROM orders WHERE id::text = ?");
        QueryScopeInfo scope2 = badCast.statements().get(0).scopes().get(0);
        assertThat(scope2.nonSargableExprColumns())
                .anyMatch(r -> r.column().equals("id") && r.functionName().equals("cast"));

        SqlStatementInfo sargable = parser.parse("SELECT id FROM orders WHERE price > ? + 10 AND id = ?::bigint");
        QueryScopeInfo scope3 = sargable.statements().get(0).scopes().get(0);
        assertThat(scope3.nonSargableExprColumns()).isEmpty();
    }

    @Test
    void upgradedFunctionOnIndexedColumnRuleFlagsNonSargableArithmeticAndCast() {
        TableMetadata orders = new TableMetadata(
                "public",
                "orders",
                Map.of(
                        "id", new ColumnMetadata("id", "bigint", false),
                        "price", new ColumnMetadata("price", "numeric", false)),
                List.of(
                        new IndexMetadata("orders_pkey", "btree", List.of("id"), Set.of(), true, true),
                        new IndexMetadata("idx_orders_price", "btree", List.of("price"), Set.of(), false, false)));
        SchemaMetadata schema = (s, t) -> "orders".equalsIgnoreCase(t) ? Optional.of(orders) : Optional.empty();
        FunctionOnIndexedColumnRule rule = new FunctionOnIndexedColumnRule();

        RuleResult r1 = rule.detect(new RuleContext(
                parser.parse("SELECT id FROM orders WHERE price * 2 > 100"), "fp1", schema, ParamHints.EMPTY));
        assertThat(r1).isInstanceOf(RuleResult.Detected.class);
        RuleResult.Detected d1 = (RuleResult.Detected) r1;
        assertThat(d1.severity()).isEqualTo(Severity.WARN);
        assertThat(d1.message()).contains("non-sargable").contains("price");

        RuleResult r2 = rule.detect(new RuleContext(
                parser.parse("SELECT id FROM orders WHERE id::text = '42'"), "fp2", schema, ParamHints.EMPTY));
        assertThat(r2).isInstanceOf(RuleResult.Detected.class);
        assertThat(((RuleResult.Detected) r2).message()).contains("id");

        RuleResult safe = rule.detect(new RuleContext(
                parser.parse("SELECT id FROM orders WHERE price > ? / 2"), "fp3", schema, ParamHints.EMPTY));
        assertThat(safe).isInstanceOf(RuleResult.Pass.class);
    }

    @Test
    void upgradedImplicitTypeCastRuleDetectsJoinKeyMismatchAndAllowsInt4EqInt8AndVarcharEqText() {
        TableMetadata users = new TableMetadata(
                "public",
                "users",
                Map.of(
                        "id", new ColumnMetadata("id", "bigint", false),
                        "code", new ColumnMetadata("code", "varchar(64)", false)),
                List.of(new IndexMetadata("users_pkey", "btree", List.of("id"), Set.of(), true, true)));
        TableMetadata orders = new TableMetadata(
                "public",
                "orders",
                Map.of(
                        "id", new ColumnMetadata("id", "bigint", false),
                        "user_id_int", new ColumnMetadata("user_id_int", "integer", false),
                        "user_id_str", new ColumnMetadata("user_id_str", "varchar(64)", false),
                        "user_code_text", new ColumnMetadata("user_code_text", "text", false)),
                List.of());
        SchemaMetadata schema = (s, t) -> switch (t.toLowerCase()) {
            case "users" -> Optional.of(users);
            case "orders" -> Optional.of(orders);
            default -> Optional.empty();
        };
        ImplicitTypeCastRule rule = new ImplicitTypeCastRule();

        // Cross-family JOIN mismatch: varchar = bigint -> MUST trigger
        RuleResult mismatch = rule.detect(new RuleContext(
                parser.parse("SELECT o.id FROM orders o JOIN users u ON o.user_id_str = u.id"),
                "fp4", schema, ParamHints.EMPTY));
        assertThat(mismatch).isInstanceOf(RuleResult.Detected.class);
        RuleResult.Detected dm = (RuleResult.Detected) mismatch;
        assertThat(dm.severity()).isEqualTo(Severity.WARN);
        assertThat(dm.message()).contains("Incompatible JOIN key types");

        // PG-safe cross-type integer JOIN: int4 = int8 -> MUST NOT trigger
        RuleResult intPromo = rule.detect(new RuleContext(
                parser.parse("SELECT o.id FROM orders o JOIN users u ON o.user_id_int = u.id"),
                "fp5", schema, ParamHints.EMPTY));
        assertThat(intPromo).isInstanceOf(RuleResult.Pass.class);

        // Binary-coercible text JOIN: varchar = text -> MUST NOT trigger
        RuleResult textJoin = rule.detect(new RuleContext(
                parser.parse("SELECT o.id FROM orders o JOIN users u ON o.user_code_text = u.code"),
                "fp6", schema, ParamHints.EMPTY));
        assertThat(textJoin).isInstanceOf(RuleResult.Pass.class);
    }

    @Test
    void extractsCorrelatedSelectSubqueryNotInUnionCteAndScopeFlags() {
        StatementInfo correlated = parser.parse(
                "SELECT u.id, (SELECT COUNT(*) FROM orders o WHERE o.user_id = u.id) FROM users u")
                .statements().get(0);
        assertThat(correlated.hasOptimizerFlag(StatementInfo.FLAG_CORRELATED_SELECT_SUBQUERY)).isTrue();
        assertThat(correlated.complexity().correlatedSubqueryCount()).isEqualTo(1);

        StatementInfo uncorrelated = parser.parse(
                "SELECT u.id, (SELECT COUNT(*) FROM orders o WHERE o.status = 'PAID') FROM users u")
                .statements().get(0);
        assertThat(uncorrelated.hasOptimizerFlag(StatementInfo.FLAG_CORRELATED_SELECT_SUBQUERY)).isFalse();

        StatementInfo notIn = parser.parse(
                "SELECT u.id FROM users u WHERE u.id NOT IN (SELECT o.user_id FROM orders o)")
                .statements().get(0);
        assertThat(notIn.hasOptimizerFlag(StatementInfo.FLAG_NOT_IN_SUBQUERY)).isTrue();
        assertThat(notIn.notInSubqueries()).hasSize(1);
        assertThat(notIn.notInSubqueries().get(0).subqueryTable()).isEqualTo("orders");
        assertThat(notIn.notInSubqueries().get(0).subqueryColumn()).isEqualTo("user_id");
        assertThat(notIn.notInSubqueries().get(0).subqueryHasNotNullGuard()).isFalse();

        StatementInfo notInSafe = parser.parse(
                "SELECT u.id FROM users u WHERE u.id NOT IN (SELECT o.user_id FROM orders o WHERE o.user_id IS NOT NULL)")
                .statements().get(0);
        assertThat(notInSafe.notInSubqueries().get(0).subqueryHasNotNullGuard()).isTrue();

        StatementInfo unionDistinct = parser.parse(
                "SELECT id FROM a UNION SELECT id FROM b UNION ALL SELECT id FROM c").statements().get(0);
        assertThat(unionDistinct.hasOptimizerFlag(StatementInfo.FLAG_UNION_DISTINCT)).isTrue();
        assertThat(unionDistinct.complexity().unionDistinctCount()).isEqualTo(1);

        StatementInfo cteMultiAndMat = parser.parse(
                "WITH recent AS MATERIALIZED (SELECT id FROM orders) SELECT * FROM recent r1 JOIN recent r2 ON r1.id = r2.id")
                .statements().get(0);
        assertThat(cteMultiAndMat.hasOptimizerFlag(StatementInfo.FLAG_MATERIALIZED_CTE)).isTrue();
        assertThat(cteMultiAndMat.hasOptimizerFlag(StatementInfo.FLAG_MULTI_REF_CTE)).isTrue();
        assertThat(cteMultiAndMat.complexity().materializedCteCount()).isEqualTo(1);

        StatementInfo havingAndOrder = parser.parse(
                "SELECT DISTINCT status, created_at FROM orders GROUP BY status, created_at "
                        + "HAVING status = 'PAID' AND COUNT(*) > 0 ORDER BY status ASC NULLS FIRST, created_at DESC NULLS LAST")
                .statements().get(0);
        assertThat(havingAndOrder.hasOptimizerFlag(StatementInfo.FLAG_HAVING_NON_AGGREGATE)).isTrue();
        // Plain HAVING COUNT(*) > 0 is a post-GROUP BY group filter, NOT a scalar EXISTS candidate.
        assertThat(havingAndOrder.hasOptimizerFlag(StatementInfo.FLAG_COUNT_EXISTENCE_CHECK)).isFalse();
        StatementInfo reversedCountExistence = parser.parse(
                "SELECT id FROM users u WHERE 0 < (SELECT COUNT(*) FROM orders o WHERE o.user_id = u.id)")
                .statements().get(0);
        assertThat(reversedCountExistence.hasOptimizerFlag(StatementInfo.FLAG_COUNT_EXISTENCE_CHECK)).isTrue();
        StatementInfo falseReversedCount = parser.parse(
                "SELECT id FROM users u WHERE 0 > (SELECT COUNT(*) FROM orders o WHERE o.user_id = u.id)")
                .statements().get(0);
        assertThat(falseReversedCount.hasOptimizerFlag(StatementInfo.FLAG_COUNT_EXISTENCE_CHECK)).isFalse();
        QueryScopeInfo scope = havingAndOrder.scopes().get(0);
        assertThat(scope.hasScopeFlag(QueryScopeInfo.SCOPE_SINGLE_BASE_TABLE)).isTrue();
        assertThat(scope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_DISTINCT)).isTrue();
        assertThat(scope.havingNonAggregateColumns()).anyMatch(c -> c.column().equals("status"));
        assertThat(scope.orderByItems()).containsExactly(
                new OrderByItem("orders", "status", false, OrderByItem.NullsOrder.FIRST),
                new OrderByItem("orders", "created_at", true, OrderByItem.NullsOrder.LAST));

        StatementInfo ilikeAndOuter = parser.parse(
                "SELECT COUNT(DISTINCT o.id) FROM orders o LEFT JOIN items i ON o.id = i.order_id "
                        + "WHERE o.title ILIKE '%phone%' AND COALESCE(i.sku, '') = 'X' AND o.status <> 'CANCELLED'")
                .statements().get(0);
        assertThat(ilikeAndOuter.hasOptimizerFlag(StatementInfo.FLAG_ILIKE_OR_IREGEX)).isTrue();
        assertThat(ilikeAndOuter.ilikeColumns()).anyMatch(c -> c.column().equals("title"));
        assertThat(ilikeAndOuter.negativeFilterColumns()).anyMatch(c -> c.column().equals("status"));
        QueryScopeInfo outerScope = ilikeAndOuter.scopes().get(0);
        assertThat(outerScope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_COUNT_DISTINCT)).isTrue();
        assertThat(outerScope.hasScopeFlag(QueryScopeInfo.SCOPE_HAS_NON_STRICT_OUTER_WHERE)).isTrue();
        assertThat(outerScope.leftJoins()).hasSize(1);
        assertThat(outerScope.leftJoins().get(0).rightInstanceKey()).isEqualTo("i");
        assertThat(outerScope.leftJoins().get(0).rightTable()).isEqualTo("items");
    }

    @Test
    void auditRegressionsZeroLiteralLeakageComplexHavingAggregatesSelfCrossJoinAndIsDistinctFrom() {
        // 1. Zero SQL literal leakage in nonSargableExprColumns & FunctionOnIndexedColumnRule messages
        StatementInfo secretExpr = parser.parse(
                "SELECT id FROM orders WHERE code || 'SUPER_SECRET_TOKEN_999' = ? AND price + 987654 > 0 AND -price < 0")
                .statements().get(0);
        QueryScopeInfo sScope = secretExpr.scopes().get(0);
        assertThat(sScope.nonSargableExprColumns()).hasSizeGreaterThanOrEqualTo(3);
        for (var ref : sScope.nonSargableExprColumns()) {
            assertThat(ref.normalizedExpression())
                    .doesNotContain("super_secret_token_999")
                    .doesNotContain("987654");
        }
        TableMetadata orders = new TableMetadata(
                "public",
                "orders",
                Map.of("code", new ColumnMetadata("code", "text", false)),
                List.of(new IndexMetadata("idx_orders_code", "btree", List.of("code"), Set.of(), false, false)));
        RuleResult res = new FunctionOnIndexedColumnRule().detect(new RuleContext(
                parser.parse("SELECT id FROM orders WHERE code || 'TOP_SECRET_PII' = ?"),
                "fp-sec",
                (s, t) -> Optional.of(orders),
                ParamHints.EMPTY));
        assertThat(res).isInstanceOf(RuleResult.Detected.class);
        RuleResult.Detected det = (RuleResult.Detected) res;
        assertThat(det.message()).doesNotContain("TOP_SECRET_PII").doesNotContain("top_secret_pii");
        assertThat(det.suggestion()).doesNotContain("TOP_SECRET_PII").doesNotContain("top_secret_pii");

        // 2. Complex HAVING expressions wrapping aggregates must NOT trigger FLAG_HAVING_NON_AGGREGATE
        StatementInfo castHaving = parser.parse(
                "SELECT status FROM orders GROUP BY status HAVING COUNT(*)::int > 5").statements().get(0);
        assertThat(castHaving.hasOptimizerFlag(StatementInfo.FLAG_HAVING_NON_AGGREGATE)).isFalse();

        StatementInfo caseHaving = parser.parse(
                "SELECT status FROM orders GROUP BY status HAVING CASE WHEN SUM(price) > 0 THEN 1 ELSE 0 END = 1")
                .statements().get(0);
        assertThat(caseHaving.hasOptimizerFlag(StatementInfo.FLAG_HAVING_NON_AGGREGATE)).isFalse();

        StatementInfo betweenHaving = parser.parse(
                "SELECT status FROM orders GROUP BY status HAVING COUNT(*) BETWEEN 1 AND 10").statements().get(0);
        assertThat(betweenHaving.hasOptimizerFlag(StatementInfo.FLAG_HAVING_NON_AGGREGATE)).isFalse();

        // 3. Unaliased self CROSS JOIN must NOT set SCOPE_SINGLE_BASE_TABLE
        StatementInfo selfCross = parser.parse("SELECT * FROM users CROSS JOIN users").statements().get(0);
        assertThat(selfCross.scopes().get(0).hasScopeFlag(QueryScopeInfo.SCOPE_SINGLE_BASE_TABLE)).isFalse();

        // 4. IS DISTINCT FROM (without NOT) is also non-strict on NULL and blocks outer-join reduction
        StatementInfo distinctFrom = parser.parse(
                "SELECT o.id FROM orders o LEFT JOIN items i ON o.id = i.order_id WHERE i.sku IS DISTINCT FROM 'X'")
                .statements().get(0);
        assertThat(distinctFrom.scopes().get(0).hasScopeFlag(QueryScopeInfo.SCOPE_HAS_NON_STRICT_OUTER_WHERE))
                .isTrue();
    }
}
