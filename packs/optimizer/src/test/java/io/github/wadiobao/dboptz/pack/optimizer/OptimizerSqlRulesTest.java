package io.github.wadiobao.dboptz.pack.optimizer;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import io.github.wadiobao.dboptz.kernel.engine.Fingerprints;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.pack.optimizer.sql.CorrelatedSelectSubqueryRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.CountForExistenceRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.CrossTableOrJoinRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.CteOptimizationFenceRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.HavingNonAggregateRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.HibernateInMemoryPaginationRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.IlikeWithoutTrigramRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.MixedDirectionOrderByRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.MultiOneToManyFanoutJoinRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.NonStrictOuterJoinPredicateRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.NotInNullableSubqueryRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.PartialIndexCandidateRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.RedundantCountJoinRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.RedundantDistinctRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.ToastColumnInListQueryRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.UnionVsUnionAllRule;
import io.github.wadiobao.dboptz.pack.optimizer.sql.UnusedLeftJoinRule;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.metadata.ColumnMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.ForeignKeyMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.IndexMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableMetadata;
import io.github.wadiobao.dboptz.sql.api.metadata.TableStatsMetadata;
import io.github.wadiobao.dboptz.sql.api.pack.RulePack;
import io.github.wadiobao.dboptz.sql.api.pack.RulePackLoader;
import io.github.wadiobao.dboptz.sql.api.parse.ParserConfig;
import io.github.wadiobao.dboptz.sql.engine.CachingSqlParser;
import io.github.wadiobao.dboptz.sql.engine.Outcome;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies all 17 SQL rules in {@link OptimizerRulePack} — both positive detection and strict
 * zero-false-positive guardrails (PostgreSQL 15–17 planner semantics and Hibernate/JPA patterns).
 */
class OptimizerSqlRulesTest {

    private static RuleEngine engine(SchemaMetadata schema) {
        OptimizerRulePack pack = new OptimizerRulePack();
        List<SqlRule> rules = pack.createRules(new RulePackConfig(Map.of("enabled", true)));
        return new RuleEngine(
                CachingSqlParser.create(ParserConfig.defaults()),
                new RuleRegistry(rules),
                new ModeResolver(Mode.SUGGEST, Map.of()),
                Clock.systemUTC(),
                false,
                schema);
    }

    private static SchemaMetadata richSchema() {
        String pendingHash = Fingerprints.hash("PENDING");
        String paidHash = Fingerprints.hash("PAID");

        Map<String, ColumnMetadata> orderCols = new LinkedHashMap<>();
        orderCols.put("id", new ColumnMetadata("id", "bigint", false, Map.of(), 8, Map.of()));
        orderCols.put("tenant_id", new ColumnMetadata("tenant_id", "bigint", false, Map.of(), 8, Map.of()));
        orderCols.put("customer_id", new ColumnMetadata("customer_id", "bigint", false, Map.of(), 8, Map.of()));
        orderCols.put("status", new ColumnMetadata("status", "text", false, Map.of(), 8,
                Map.of(pendingHash, 0.01d, paidHash, 0.85d)));
        orderCols.put("created_at", new ColumnMetadata("created_at", "timestamp without time zone", false, Map.of(), 8, Map.of()));
        orderCols.put("notes", new ColumnMetadata("notes", "text", true, Map.of(), 120, Map.of()));
        orderCols.put("payload_json", new ColumnMetadata("payload_json", "jsonb", true, Map.of(), 2048, Map.of()));
        orderCols.put("nullable_uq", new ColumnMetadata("nullable_uq", "text", true, Map.of(), 16, Map.of()));
        orderCols.put("nnd_uq", new ColumnMetadata("nnd_uq", "text", true, Map.of(), 16, Map.of()));
        orderCols.put("trgm_title", new ColumnMetadata("trgm_title", "text", true, Map.of(), 32, Map.of()));

        List<IndexMetadata> orderIndexes = List.of(
                new IndexMetadata("orders_pkey", "btree", List.of("id"), Set.of(), true, true),
                new IndexMetadata("orders_tenant_idx", "btree", List.of("tenant_id"), Set.of(), false, false),
                new IndexMetadata("orders_status_idx", "btree", List.of("status"), Set.of(), false, false),
                new IndexMetadata("orders_mixed_idx", "btree", List.of("tenant_id", "created_at"), Set.of(),
                        false, false, false, List.of(), false, List.of(false, true), List.of()),
                new IndexMetadata("orders_nuq", "btree", List.of("nullable_uq"), Set.of(), true, false, false),
                new IndexMetadata("orders_nnd_uq", "btree", List.of("nnd_uq"), Set.of(),
                        true, false, false, List.of(), true, List.of(), List.of()),
                new IndexMetadata("orders_trgm_idx", "gin", List.of("trgm_title"), Set.of(),
                        false, false, false, List.of(), false, List.of(), List.of("gin_trgm_ops")));

        TableMetadata orders = new TableMetadata(
                "public", "orders", orderCols, List.copyOf(orderCols.keySet()), orderIndexes,
                new TableStatsMetadata(200_000L, 200_000L, 0L),
                List.of(new ForeignKeyMetadata("fk_orders_cust", "public", "orders",
                        List.of("customer_id"), "public", "customers", List.of("id"), false)),
                List.of());

        Map<String, ColumnMetadata> itemCols = new LinkedHashMap<>();
        itemCols.put("id", new ColumnMetadata("id", "bigint", false));
        itemCols.put("order_id", new ColumnMetadata("order_id", "bigint", false));
        itemCols.put("sku", new ColumnMetadata("sku", "text", false));
        TableMetadata orderItems = new TableMetadata(
                "public", "order_items", itemCols, List.copyOf(itemCols.keySet()),
                List.of(new IndexMetadata("order_items_pkey", "btree", List.of("id"), Set.of(), true, true)),
                new TableStatsMetadata(500_000L, 500_000L, 0L),
                List.of(new ForeignKeyMetadata("fk_items_order", "public", "order_items",
                        List.of("order_id"), "public", "orders", List.of("id"), true)),
                List.of());

        Map<String, ColumnMetadata> payCols = new LinkedHashMap<>();
        payCols.put("id", new ColumnMetadata("id", "bigint", false));
        payCols.put("order_id", new ColumnMetadata("order_id", "bigint", false));
        payCols.put("amount", new ColumnMetadata("amount", "bigint", false));
        TableMetadata payments = new TableMetadata(
                "public", "payments", payCols, List.copyOf(payCols.keySet()),
                List.of(new IndexMetadata("payments_pkey", "btree", List.of("id"), Set.of(), true, true)),
                new TableStatsMetadata(300_000L, 300_000L, 0L),
                List.of(new ForeignKeyMetadata("fk_pay_order", "public", "payments",
                        List.of("order_id"), "public", "orders", List.of("id"), true)),
                List.of());

        // 1:1 child table (order_id is UNIQUE!) -> MUST NOT trigger fan-out
        Map<String, ColumnMetadata> metaCols = new LinkedHashMap<>();
        metaCols.put("id", new ColumnMetadata("id", "bigint", false));
        metaCols.put("order_id", new ColumnMetadata("order_id", "bigint", false));
        TableMetadata orderMeta = new TableMetadata(
                "public", "order_metadata", metaCols, List.copyOf(metaCols.keySet()),
                List.of(
                        new IndexMetadata("order_meta_pkey", "btree", List.of("id"), Set.of(), true, true),
                        new IndexMetadata("order_meta_order_uq", "btree", List.of("order_id"), Set.of(), true, false)),
                new TableStatsMetadata(200_000L, 200_000L, 0L),
                List.of(new ForeignKeyMetadata("fk_meta_order", "public", "order_metadata",
                        List.of("order_id"), "public", "orders", List.of("id"), true)),
                List.of());

        Map<String, ColumnMetadata> custCols = new LinkedHashMap<>();
        custCols.put("id", new ColumnMetadata("id", "bigint", false));
        custCols.put("name", new ColumnMetadata("name", "text", false));
        custCols.put("nullable_ref", new ColumnMetadata("nullable_ref", "bigint", true));
        TableMetadata customers = new TableMetadata(
                "public", "customers", custCols, List.copyOf(custCols.keySet()),
                List.of(new IndexMetadata("customers_pkey", "btree", List.of("id"), Set.of(), true, true)),
                new TableStatsMetadata(50_000L, 50_000L, 0L),
                List.of(), List.of());

        return (s, t) -> switch (t.toLowerCase()) {
            case "orders" -> Optional.of(orders);
            case "order_items" -> Optional.of(orderItems);
            case "payments" -> Optional.of(payments);
            case "order_metadata" -> Optional.of(orderMeta);
            case "customers" -> Optional.of(customers);
            default -> Optional.empty();
        };
    }

    @Test
    void serviceLoaderDiscoversOptimizerRulePackAndOptInActivationWorks() {
        List<RulePack> discovered = RulePackLoader.discover();
        assertThat(discovered).extracting(RulePack::id).contains(OptimizerRulePack.PACK_ID);

        OptimizerRulePack pack = new OptimizerRulePack();
        assertThat(pack.createRules(RulePackConfig.EMPTY)).isEmpty();
        assertThat(pack.createRules(new RulePackConfig(Map.of("enabled", false)))).isEmpty();
        assertThat(pack.createRules(new RulePackConfig(Map.of("enabled", true)))).hasSize(17);
        assertThat(pack.knownRuleIds()).hasSize(17);
    }

    @Test
    void pillar1IndexRulesFireAccuratelyWithoutFalsePositives() {
        RuleEngine eng = engine(richSchema());

        // 1. OPT_MIXED_DIRECTION_ORDER_BY
        Outcome mixed = eng.evaluate("SELECT id FROM orders ORDER BY status ASC, created_at DESC");
        assertThat(mixed.findings()).extracting(Finding::ruleId).contains(MixedDirectionOrderByRule.RULE_ID);

        // Single-col DESC -> free backward scan -> MUST NOT fire
        Outcome singleDesc = eng.evaluate("SELECT id FROM orders ORDER BY created_at DESC");
        assertThat(singleDesc.findings()).extracting(Finding::ruleId).doesNotContain(MixedDirectionOrderByRule.RULE_ID);

        // Leading col fixed by equality -> only 1 free sort col -> MUST NOT fire
        Outcome eqFixed = eng.evaluate("SELECT id FROM orders WHERE status = ? ORDER BY status ASC, created_at DESC");
        assertThat(eqFixed.findings()).extracting(Finding::ruleId).doesNotContain(MixedDirectionOrderByRule.RULE_ID);

        // Already matched by orders_mixed_idx (tenant_id ASC, created_at DESC) -> MUST NOT fire
        Outcome matchedIdx = eng.evaluate("SELECT id FROM orders ORDER BY tenant_id ASC, created_at DESC");
        assertThat(matchedIdx.findings()).extracting(Finding::ruleId).doesNotContain(MixedDirectionOrderByRule.RULE_ID);

        // 2. OPT_ILIKE_WITHOUT_TRIGRAM
        Outcome ilikeUnindexed = eng.evaluate("SELECT id FROM orders WHERE notes ILIKE 'abc%'");
        assertThat(ilikeUnindexed.findings()).extracting(Finding::ruleId).contains(IlikeWithoutTrigramRule.RULE_ID);

        // Has gin_trgm_ops index -> MUST NOT fire
        Outcome ilikeTrgm = eng.evaluate("SELECT id FROM orders WHERE trgm_title ILIKE '%abc%'");
        assertThat(ilikeTrgm.findings()).extracting(Finding::ruleId).doesNotContain(IlikeWithoutTrigramRule.RULE_ID);

        // 3. OPT_PARTIAL_INDEX_CANDIDATE (rare MCV 1% vs common MCV 85%)
        Outcome rareStatus = eng.evaluate("SELECT id FROM orders WHERE status = 'PENDING'");
        assertThat(rareStatus.findings()).extracting(Finding::ruleId).contains(PartialIndexCandidateRule.RULE_ID);
        assertThat(rareStatus.findings()).noneMatch(f -> f.message().contains("PENDING")); // zero-literal guarantee!

        Outcome commonStatus = eng.evaluate("SELECT id FROM orders WHERE status = 'PAID'");
        assertThat(commonStatus.findings()).extracting(Finding::ruleId).doesNotContain(PartialIndexCandidateRule.RULE_ID);

        // 4. OPT_CROSS_TABLE_OR_JOIN
        Outcome crossOr = eng.evaluate(
                "SELECT o.id FROM orders o JOIN customers c ON c.id = o.customer_id "
                        + "WHERE o.status = 'PAID' OR c.name = 'alice'");
        assertThat(crossOr.findings()).extracting(Finding::ruleId).contains(CrossTableOrJoinRule.RULE_ID);

        // Single-table OR where BOTH columns have B-tree leading indexes (BitmapOr) -> MUST NOT fire
        Outcome bitmapOr = eng.evaluate("SELECT id FROM orders WHERE tenant_id = ? OR status = ?");
        assertThat(bitmapOr.findings()).extracting(Finding::ruleId).doesNotContain(CrossTableOrJoinRule.RULE_ID);

        // Single-table OR where one column is unindexed on large table -> fires
        Outcome unindexedOr = eng.evaluate("SELECT id FROM orders WHERE tenant_id = ? OR notes = ?");
        assertThat(unindexedOr.findings()).extracting(Finding::ruleId).contains(CrossTableOrJoinRule.RULE_ID);
    }

    @Test
    void pillar2JoinRulesCatchFanoutOuterPushdownCountJoinAndUnusedLeftJoin() {
        RuleEngine eng = engine(richSchema());

        // 5. OPT_MULTI_ONE_TO_MANY_FANOUT_JOIN (orders -> order_items AND orders -> payments)
        Outcome fanout = eng.evaluate(
                "SELECT o.id, i.sku, p.amount FROM orders o "
                        + "LEFT JOIN order_items i ON i.order_id = o.id "
                        + "LEFT JOIN payments p ON p.order_id = o.id LIMIT 10");
        assertThat(fanout.findings()).extracting(Finding::ruleId).contains(MultiOneToManyFanoutJoinRule.RULE_ID);

        // One 1:N child + one 1:1 UNIQUE FK child (order_metadata) -> MUST NOT fire
        Outcome oneToOne = eng.evaluate(
                "SELECT o.id, i.sku, m.id FROM orders o "
                        + "LEFT JOIN order_items i ON i.order_id = o.id "
                        + "LEFT JOIN order_metadata m ON m.order_id = o.id LIMIT 10");
        assertThat(oneToOne.findings()).extracting(Finding::ruleId).doesNotContain(MultiOneToManyFanoutJoinRule.RULE_ID);

        // 6. OPT_NON_STRICT_OUTER_JOIN_PREDICATE
        Outcome nonStrict = eng.evaluate(
                "SELECT o.id FROM orders o LEFT JOIN order_items i ON i.order_id = o.id "
                        + "WHERE COALESCE(i.sku, 'X') = 'X'");
        assertThat(nonStrict.findings()).extracting(Finding::ruleId).contains(NonStrictOuterJoinPredicateRule.RULE_ID);

        // Plain strict equality -> PG reduce_outer_joins handles it -> MUST NOT fire
        Outcome strictOuter = eng.evaluate(
                "SELECT o.id FROM orders o LEFT JOIN order_items i ON i.order_id = o.id WHERE i.sku = 'A'");
        assertThat(strictOuter.findings()).extracting(Finding::ruleId)
                .doesNotContain(NonStrictOuterJoinPredicateRule.RULE_ID);

        // 7. OPT_REDUNDANT_COUNT_JOIN
        Outcome countJoin = eng.evaluate(
                "SELECT COUNT(DISTINCT o.id) FROM orders o LEFT JOIN order_items i ON i.order_id = o.id");
        assertThat(countJoin.findings()).extracting(Finding::ruleId).contains(RedundantCountJoinRule.RULE_ID);

        // 8. OPT_UNUSED_LEFT_JOIN
        Outcome unusedLj = eng.evaluate(
                "SELECT o.id, o.status FROM orders o LEFT JOIN order_items i ON i.order_id = o.id WHERE o.tenant_id = ?");
        assertThat(unusedLj.findings()).extracting(Finding::ruleId).contains(UnusedLeftJoinRule.RULE_ID);

        // Referenced in SELECT -> MUST NOT fire
        Outcome usedLj = eng.evaluate(
                "SELECT o.id, i.sku FROM orders o LEFT JOIN order_items i ON i.order_id = o.id LIMIT 10");
        assertThat(usedLj.findings()).extracting(Finding::ruleId).doesNotContain(UnusedLeftJoinRule.RULE_ID);
    }

    @Test
    void pillar3SubqueryAndCteRulesRespectPostgres15To17PlannerSemantics() {
        RuleEngine eng = engine(richSchema());

        // 9. OPT_CORRELATED_SELECT_SUBQUERY
        Outcome corr = eng.evaluate(
                "SELECT o.id, (SELECT COUNT(*) FROM order_items i WHERE i.order_id = o.id) FROM orders o");
        assertThat(corr.findings()).extracting(Finding::ruleId).contains(CorrelatedSelectSubqueryRule.RULE_ID);

        // Small LIMIT <= 20 exempt
        Outcome corrSmallLimit = eng.evaluate(
                "SELECT o.id, (SELECT COUNT(*) FROM order_items i WHERE i.order_id = o.id) FROM orders o LIMIT 10");
        assertThat(corrSmallLimit.findings()).extracting(Finding::ruleId)
                .doesNotContain(CorrelatedSelectSubqueryRule.RULE_ID);

        // 10. OPT_NOT_IN_NULLABLE_SUBQUERY
        Outcome nullableNotIn = eng.evaluate(
                "SELECT o.id FROM orders o WHERE o.customer_id NOT IN (SELECT c.nullable_ref FROM customers c)");
        assertThat(nullableNotIn.findings()).extracting(Finding::ruleId).contains(NotInNullableSubqueryRule.RULE_ID);

        // Both sides NOT NULL and no outer join -> MUST NOT fire
        Outcome safeNotIn = eng.evaluate(
                "SELECT o.id FROM orders o WHERE o.customer_id NOT IN (SELECT c.id FROM customers c)");
        assertThat(safeNotIn.findings()).extracting(Finding::ruleId).doesNotContain(NotInNullableSubqueryRule.RULE_ID);

        // 11. OPT_CTE_OPTIMIZATION_FENCE
        Outcome matCte = eng.evaluate("WITH c AS MATERIALIZED (SELECT id FROM orders) SELECT id FROM c");
        assertThat(matCte.findings()).extracting(Finding::ruleId).contains(CteOptimizationFenceRule.RULE_ID);

        Outcome multiRefCte = eng.evaluate(
                "WITH c AS (SELECT id FROM orders) SELECT a.id FROM c a JOIN c b ON a.id = b.id");
        assertThat(multiRefCte.findings()).extracting(Finding::ruleId).contains(CteOptimizationFenceRule.RULE_ID);

        // Plain single-ref CTE (PG 12-17 inlines automatically!) -> MUST NOT fire
        Outcome singleRefCte = eng.evaluate("WITH c AS (SELECT id FROM orders) SELECT id FROM c WHERE id = 1");
        assertThat(singleRefCte.findings()).extracting(Finding::ruleId).doesNotContain(CteOptimizationFenceRule.RULE_ID);

        // 12. OPT_COUNT_FOR_EXISTENCE
        Outcome countExists = eng.evaluate(
                "SELECT o.id FROM orders o WHERE (SELECT COUNT(*) FROM order_items i WHERE i.order_id = o.id) > 0");
        assertThat(countExists.findings()).extracting(Finding::ruleId).contains(CountForExistenceRule.RULE_ID);

        // 13. OPT_HAVING_NON_AGGREGATE
        Outcome havingNonAgg = eng.evaluate(
                "SELECT status, COUNT(*) FROM orders GROUP BY status HAVING status = 'PAID' AND COUNT(*) > 5");
        assertThat(havingNonAgg.findings()).extracting(Finding::ruleId).contains(HavingNonAggregateRule.RULE_ID);

        // ROLLUP -> MUST NOT fire
        Outcome rollupHaving = eng.evaluate(
                "SELECT status, COUNT(*) FROM orders GROUP BY ROLLUP(status) HAVING status IS NOT NULL");
        assertThat(rollupHaving.findings()).extracting(Finding::ruleId).doesNotContain(HavingNonAggregateRule.RULE_ID);

        // 14. OPT_UNION_VS_UNION_ALL
        Outcome unionDistinct = eng.evaluate("SELECT id FROM orders UNION SELECT id FROM customers");
        assertThat(unionDistinct.findings()).extracting(Finding::ruleId).contains(UnionVsUnionAllRule.RULE_ID);

        Outcome unionAll = eng.evaluate("SELECT id FROM orders UNION ALL SELECT id FROM customers");
        assertThat(unionAll.findings()).extracting(Finding::ruleId).doesNotContain(UnionVsUnionAllRule.RULE_ID);
    }

    @Test
    void pillar4And5ToastDistinctAndHibernateInMemoryPaginationRules() {
        RuleEngine eng = engine(richSchema());

        // 15. OPT_TOAST_COLUMN_IN_LIST_QUERY (payload_json avg_width = 2048B)
        Outcome toastList = eng.evaluate("SELECT id, payload_json FROM orders WHERE tenant_id = ? LIMIT 100");
        assertThat(toastList.findings()).extracting(Finding::ruleId).contains(ToastColumnInListQueryRule.RULE_ID);

        // Single-row PK lookup -> MUST NOT fire
        Outcome toastPk = eng.evaluate("SELECT id, payload_json FROM orders WHERE id = ?");
        assertThat(toastPk.findings()).extracting(Finding::ruleId).doesNotContain(ToastColumnInListQueryRule.RULE_ID);

        // 16. OPT_REDUNDANT_DISTINCT
        Outcome pkDistinct = eng.evaluate("SELECT DISTINCT id, status FROM orders");
        assertThat(pkDistinct.findings()).extracting(Finding::ruleId).contains(RedundantDistinctRule.RULE_ID);

        // PG 15+ UNIQUE NULLS NOT DISTINCT -> redundant!
        Outcome nndDistinct = eng.evaluate("SELECT DISTINCT nnd_uq FROM orders");
        assertThat(nndDistinct.findings()).extracting(Finding::ruleId).contains(RedundantDistinctRule.RULE_ID);

        // Standard nullable UNIQUE NULLS DISTINCT -> MUST NOT fire
        Outcome nullableUqDistinct = eng.evaluate("SELECT DISTINCT nullable_uq FROM orders");
        assertThat(nullableUqDistinct.findings()).extracting(Finding::ruleId)
                .doesNotContain(RedundantDistinctRule.RULE_ID);

        // DISTINCT ON -> MUST NOT fire
        Outcome distinctOn = eng.evaluate("SELECT DISTINCT ON (status) id, status FROM orders ORDER BY status, id");
        assertThat(distinctOn.findings()).extracting(Finding::ruleId).doesNotContain(RedundantDistinctRule.RULE_ID);

        // 17. LINT_HIBERNATE_IN_MEMORY_PAGINATION (HHH90003004 signature: 1:N LEFT JOIN + ORDER BY + no LIMIT)
        Outcome hhh = eng.evaluate(
                "SELECT o.id, o.status, i.id, i.sku FROM orders o "
                        + "LEFT JOIN order_items i ON i.order_id = o.id ORDER BY o.created_at DESC");
        assertThat(hhh.findings()).extracting(Finding::ruleId).contains(HibernateInMemoryPaginationRule.RULE_ID);

        // With LIMIT -> MUST NOT fire
        Outcome withLimit = eng.evaluate(
                "SELECT o.id, o.status, i.id, i.sku FROM orders o "
                        + "LEFT JOIN order_items i ON i.order_id = o.id ORDER BY o.created_at DESC LIMIT 20");
        assertThat(withLimit.findings()).extracting(Finding::ruleId)
                .doesNotContain(HibernateInMemoryPaginationRule.RULE_ID);
    }

    @Test
    void auditRegressionsPreventCrossTableCollisionFunctionFilterFalsePositivesAndUnionOrFalsePositives() {
        RuleEngine eng = engine(richSchema());

        // 1. ToastColumnInListQueryRule: WHERE c.id = ? on joined customers MUST NOT falsely exempt orders.payload_json!
        Outcome joinedToast = eng.evaluate(
                "SELECT o.id, o.payload_json FROM orders o JOIN customers c ON c.id = o.customer_id WHERE c.id = ?");
        assertThat(joinedToast.findings()).extracting(Finding::ruleId).contains(ToastColumnInListQueryRule.RULE_ID);

        // 2. UnusedLeftJoinRule & RedundantCountJoinRule: LEFT JOIN filtered via LOWER(i.sku) MUST NOT be flagged unused!
        Outcome fnFilteredLeftJoin = eng.evaluate(
                "SELECT o.id FROM orders o LEFT JOIN order_items i ON i.order_id = o.id WHERE LOWER(i.sku) = 'abc'");
        assertThat(fnFilteredLeftJoin.findings()).extracting(Finding::ruleId).doesNotContain(UnusedLeftJoinRule.RULE_ID);

        Outcome fnFilteredCountJoin = eng.evaluate(
                "SELECT COUNT(DISTINCT o.id) FROM orders o LEFT JOIN order_items i ON i.order_id = o.id "
                        + "WHERE LOWER(i.sku) = 'abc'");
        assertThat(fnFilteredCountJoin.findings()).extracting(Finding::ruleId)
                .doesNotContain(RedundantCountJoinRule.RULE_ID);

        // 3. CrossTableOrJoinRule: Two independent single-table ORs across UNION ALL MUST NOT fire cross-table OR!
        Outcome unionSingleTableOrs = eng.evaluate(
                "SELECT o.id FROM orders o WHERE o.tenant_id = ? OR o.status = ? "
                        + "UNION ALL SELECT c.id FROM customers c WHERE c.id = ? OR c.id = ?");
        assertThat(unionSingleTableOrs.findings()).extracting(Finding::ruleId)
                .doesNotContain(CrossTableOrJoinRule.RULE_ID);

        // 4. PartialIndexCandidateRule: Multi-value IN ('PENDING', 'PAID') must NOT suggest single-value WHERE status = <value>
        Outcome multiIn = eng.evaluate("SELECT id FROM orders WHERE status IN ('PENDING', 'PAID')");
        assertThat(multiIn.findings()).extracting(Finding::ruleId).doesNotContain(PartialIndexCandidateRule.RULE_ID);

        // 5. Log-forging sanitization: control chars in quoted identifiers are stripped from Finding messages
        Outcome forgedIdent = eng.evaluate("SELECT id FROM \"orders\nFORGED\" WHERE \"col\rX\" ILIKE 'abc%'");
        assertThat(forgedIdent.findings()).allSatisfy(f -> {
            assertThat(f.message()).doesNotContain("\n").doesNotContain("\r");
            if (f.suggestion() != null) {
                assertThat(f.suggestion()).doesNotContain("\n").doesNotContain("\r");
            }
        });

        // 6. H3: Anti-join (WHERE i.id IS NULL), aliased ORDER BY, and aggregate HAVING COUNT(i.id) > 0
        //    must NOT falsely trigger OPT_UNUSED_LEFT_JOIN or OPT_REDUNDANT_COUNT_JOIN
        Outcome antiJoin = eng.evaluate(
                "SELECT o.id FROM orders o LEFT JOIN order_items i ON i.order_id = o.id WHERE i.id IS NULL");
        assertThat(antiJoin.findings()).extracting(Finding::ruleId).doesNotContain(UnusedLeftJoinRule.RULE_ID);

        Outcome antiJoinCount = eng.evaluate(
                "SELECT COUNT(DISTINCT o.id) FROM orders o LEFT JOIN order_items i ON i.order_id = o.id WHERE i.id IS NULL");
        assertThat(antiJoinCount.findings()).extracting(Finding::ruleId).doesNotContain(RedundantCountJoinRule.RULE_ID);

        Outcome aliasedOrderBy = eng.evaluate(
                "SELECT o.id FROM orders o LEFT JOIN order_items i ON i.order_id = o.id ORDER BY i.sku LIMIT 10");
        assertThat(aliasedOrderBy.findings()).extracting(Finding::ruleId).doesNotContain(UnusedLeftJoinRule.RULE_ID);

        Outcome havingAgg = eng.evaluate(
                "SELECT o.id FROM orders o LEFT JOIN order_items i ON i.order_id = o.id GROUP BY o.id HAVING COUNT(i.id) > 0");
        assertThat(havingAgg.findings()).extracting(Finding::ruleId).doesNotContain(UnusedLeftJoinRule.RULE_ID);

        // 7. H4: Separate single-table ORs joined by AND must NOT trigger OPT_CROSS_TABLE_OR_JOIN
        Outcome separateOrs = eng.evaluate(
                "SELECT o.id FROM orders o JOIN customers c ON c.id = o.customer_id "
                        + "WHERE (o.status = 'A' OR o.status = 'B') AND (c.id = 1 OR c.id = 2)");
        assertThat(separateOrs.findings()).extracting(Finding::ruleId).doesNotContain(CrossTableOrJoinRule.RULE_ID);

        // 8. H5: Non-injective expression on PK (id % 2) or GROUP BY aggregate must NOT trigger OPT_REDUNDANT_DISTINCT
        Outcome nonInjectiveDistinct = eng.evaluate("SELECT DISTINCT (id % 2) FROM orders");
        assertThat(nonInjectiveDistinct.findings()).extracting(Finding::ruleId)
                .doesNotContain(RedundantDistinctRule.RULE_ID);

        Outcome groupedDistinct = eng.evaluate("SELECT DISTINCT COUNT(id) FROM orders GROUP BY status");
        assertThat(groupedDistinct.findings()).extracting(Finding::ruleId)
                .doesNotContain(RedundantDistinctRule.RULE_ID);

        // 9. H6: Single-parent PK detail lookup (WHERE o.id = ?) must NOT trigger LINT_HIBERNATE_IN_MEMORY_PAGINATION
        Outcome singleParentFetch = eng.evaluate(
                "SELECT o.id, o.status, i.id, i.sku FROM orders o "
                        + "LEFT JOIN order_items i ON i.order_id = o.id WHERE o.id = ? ORDER BY i.sku");
        assertThat(singleParentFetch.findings()).extracting(Finding::ruleId)
                .doesNotContain(HibernateInMemoryPaginationRule.RULE_ID);

        // 10. M9: Explicit PG default NULLS ordering (ASC NULLS LAST, DESC NULLS FIRST) matches B-tree index
        Outcome explicitDefaultNulls = eng.evaluate(
                "SELECT id FROM orders ORDER BY tenant_id ASC NULLS LAST, created_at DESC NULLS FIRST");
        assertThat(explicitDefaultNulls.findings()).extracting(Finding::ruleId)
                .doesNotContain(MixedDirectionOrderByRule.RULE_ID);
    }
}
