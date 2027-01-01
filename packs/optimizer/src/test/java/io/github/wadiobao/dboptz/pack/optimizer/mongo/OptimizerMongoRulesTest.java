package io.github.wadiobao.dboptz.pack.optimizer.mongo;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.MongoClientSettings;
import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.pack.RulePackConfig;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationKind;
import io.github.wadiobao.dboptz.mongo.api.pack.MongoRulePack;
import io.github.wadiobao.dboptz.mongo.api.pack.MongoRulePackLoader;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleEngine;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleRegistry;
import io.github.wadiobao.dboptz.mongo.internal.BsonAnalyzer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.bson.codecs.configuration.CodecRegistry;
import org.junit.jupiter.api.Test;

/**
 * Verifies all 6 MongoDB rules in {@link OptimizerMongoRulePack} — positive detection and MongoDB
 * 5–8 planner false-positive guardrails.
 */
class OptimizerMongoRulesTest {

    private static final CodecRegistry REGISTRY = MongoClientSettings.getDefaultCodecRegistry();

    private static List<Finding> eval(MongoOperationInfo op) {
        List<Finding> recorded = new ArrayList<>();
        FindingPublisher publisher = new FindingPublisher(
                Severity.INFO, Duration.ZERO, List.of(recorded::add));
        MongoConfig cfg = MongoConfig.defaults();
        OptimizerMongoRulePack pack = new OptimizerMongoRulePack();
        MongoRuleRegistry registry = MongoRuleRegistry.fromConfig(
                cfg,
                false,
                List.of(pack),
                Map.of(OptimizerMongoRulePack.PACK_ID, new RulePackConfig(Map.of("enabled", true))),
                List.of());
        MongoRuleEngine engine = new MongoRuleEngine(
                cfg,
                registry,
                new ModeResolver(Mode.SUGGEST, Map.of()),
                new RuntimeControl(true, false),
                publisher,
                EvaluationMetrics.NOOP,
                null,
                null);
        engine.evaluate(op, null);
        return recorded;
    }

    @Test
    void serviceLoaderDiscoversOptimizerMongoRulePackAndOptInActivationWorks() {
        List<MongoRulePack> discovered = MongoRulePackLoader.discover();
        assertThat(discovered).extracting(MongoRulePack::id).contains(OptimizerMongoRulePack.PACK_ID);

        OptimizerMongoRulePack pack = new OptimizerMongoRulePack();
        assertThat(pack.createRules(MongoConfig.defaults(), RulePackConfig.EMPTY)).isEmpty();
        assertThat(pack.createRules(MongoConfig.defaults(), new RulePackConfig(Map.of("enabled", false)))).isEmpty();
        assertThat(pack.createRules(MongoConfig.defaults(), new RulePackConfig(Map.of("enabled", true)))).hasSize(6);
        assertThat(pack.knownRuleIds()).hasSize(6);
    }

    @Test
    void mongoLookupAndStageOrderRulesRespectMongo5To8Optimizations() {
        BsonAnalyzer analyzer = new BsonAnalyzer(MongoConfig.defaults());

        // 1. MONGO_OPT_UNINDEXED_LOOKUP (non-_id foreignField)
        MongoOperationInfo lookupNonId = analyzer.analyzeAggregateOp("app", "orders", List.of(
                new Document("$lookup", new Document("from", "items")
                        .append("localField", "_id")
                        .append("foreignField", "orderId")
                        .append("as", "items"))),
                false, REGISTRY);
        assertThat(eval(lookupNonId)).extracting(Finding::ruleId).contains(MongoUnindexedLookupRule.RULE_ID);

        // foreignField == "_id" -> always indexed -> MUST NOT fire
        MongoOperationInfo lookupId = analyzer.analyzeAggregateOp("app", "orders", List.of(
                new Document("$lookup", new Document("from", "customers")
                        .append("localField", "customerId")
                        .append("foreignField", "_id")
                        .append("as", "customer"))),
                false, REGISTRY);
        assertThat(eval(lookupId)).extracting(Finding::ruleId).doesNotContain(MongoUnindexedLookupRule.RULE_ID);

        // 2. MONGO_OPT_STAGE_ORDER ($match on root field after $lookup)
        MongoOperationInfo lateMatch = analyzer.analyzeAggregateOp("app", "orders", List.of(
                new Document("$lookup", new Document("from", "customers")
                        .append("localField", "customerId")
                        .append("foreignField", "_id")
                        .append("as", "customer")),
                new Document("$match", new Document("status", "PAID"))),
                false, REGISTRY);
        assertThat(eval(lateMatch)).extracting(Finding::ruleId).contains(MongoStageOrderRule.RULE_ID);

        // $sort -> $match (MongoDB 5-8 hoists automatically!) -> MUST NOT fire
        MongoOperationInfo sortThenMatch = analyzer.analyzeAggregateOp("app", "orders", List.of(
                new Document("$sort", new Document("createdAt", -1)),
                new Document("$match", new Document("status", "PAID"))),
                false, REGISTRY);
        assertThat(eval(sortThenMatch)).extracting(Finding::ruleId).doesNotContain(MongoStageOrderRule.RULE_ID);
    }

    @Test
    void mongoPipelineLookupFacetProjectionAndLateProjectRules() {
        BsonAnalyzer analyzer = new BsonAnalyzer(MongoConfig.defaults());

        // 3. MONGO_OPT_PIPELINE_LOOKUP_NO_MATCH (pipeline-only without foreignField and no leading $match)
        MongoOperationInfo pipeLookupNoMatch = analyzer.analyzeAggregateOp("app", "orders", List.of(
                new Document("$lookup", new Document("from", "items")
                        .append("let", new Document("oid", "$_id"))
                        .append("pipeline", List.of(new Document("$project", new Document("sku", 1))))
                        .append("as", "items"))),
                false, REGISTRY);
        assertThat(eval(pipeLookupNoMatch)).extracting(Finding::ruleId)
                .contains(MongoPipelineLookupNoMatchRule.RULE_ID);

        // Concise MongoDB 5+ $lookup with localField + foreignField + pipeline -> MUST NOT fire
        MongoOperationInfo conciseLookup = analyzer.analyzeAggregateOp("app", "orders", List.of(
                new Document("$lookup", new Document("from", "items")
                        .append("localField", "_id")
                        .append("foreignField", "_id")
                        .append("pipeline", List.of(new Document("$project", new Document("sku", 1))))
                        .append("as", "items"))),
                false, REGISTRY);
        assertThat(eval(conciseLookup)).extracting(Finding::ruleId)
                .doesNotContain(MongoPipelineLookupNoMatchRule.RULE_ID);

        // 4. MONGO_OPT_FACET_NO_PRIOR_MATCH
        MongoOperationInfo facetNoMatch = analyzer.analyzeAggregateOp("app", "orders", List.of(
                new Document("$facet", new Document("byStatus", List.of(new Document("$count", "n"))))),
                false, REGISTRY);
        assertThat(eval(facetNoMatch)).extracting(Finding::ruleId)
                .contains(MongoFacetNoPriorMatchRule.RULE_ID);

        MongoOperationInfo facetWithMatch = analyzer.analyzeAggregateOp("app", "orders", List.of(
                new Document("$match", new Document("tenantId", "t1")),
                new Document("$facet", new Document("byStatus", List.of(new Document("$count", "n"))))),
                false, REGISTRY);
        assertThat(eval(facetWithMatch)).extracting(Finding::ruleId)
                .doesNotContain(MongoFacetNoPriorMatchRule.RULE_ID);

        // 5. MONGO_OPT_MISSING_PROJECTION
        MongoOperationInfo findNoProj = analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "orders", new Document("tenantId", "t1"), null, 50, null, false, REGISTRY);
        assertThat(eval(findNoProj)).extracting(Finding::ruleId)
                .contains(MongoMissingProjectionRule.RULE_ID);

        // Single-doc find (limit == 1) -> MUST NOT fire
        MongoOperationInfo findOne = analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "orders", new Document("_id", "abc"), null, 1, null, false, REGISTRY);
        assertThat(eval(findOne)).extracting(Finding::ruleId)
                .doesNotContain(MongoMissingProjectionRule.RULE_ID);

        // 6. MONGO_OPT_LATE_PROJECT
        MongoOperationInfo lateProject = analyzer.analyzeAggregateOp("app", "orders", List.of(
                new Document("$lookup", new Document("from", "customers")
                        .append("localField", "customerId")
                        .append("foreignField", "_id")
                        .append("as", "customer")),
                new Document("$project", new Document("status", 1).append("customer", 1))),
                false, REGISTRY);
        assertThat(eval(lateProject)).extracting(Finding::ruleId)
                .contains(MongoLateProjectRule.RULE_ID);
    }

    @Test
    void dualAuditRegressionsPreventGroupUnwindEarlyProjectFalsePositivesAndSharedBsonBudgetBypass() {
        BsonAnalyzer analyzer = new BsonAnalyzer(MongoConfig.defaults());

        // H11: Early $project before $lookup suppresses MONGO_OPT_LATE_PROJECT
        MongoOperationInfo earlyProject = analyzer.analyzeAggregateOp("app", "orders", List.of(
                new Document("$project", new Document("customerId", 1).append("status", 1)),
                new Document("$lookup", new Document("from", "customers")
                        .append("localField", "customerId")
                        .append("foreignField", "_id")
                        .append("as", "customer")),
                new Document("$project", new Document("status", 1).append("customer", 1))),
                false, REGISTRY);
        assertThat(eval(earlyProject)).extracting(Finding::ruleId)
                .doesNotContain(MongoLateProjectRule.RULE_ID);

        // H12: $group -> $match (HAVING) and $unwind -> $match on unwound field must NOT fire MONGO_OPT_STAGE_ORDER
        MongoOperationInfo groupHaving = analyzer.analyzeAggregateOp("app", "orders", List.of(
                new Document("$group", new Document("_id", "$status").append("total", new Document("$sum", "$amount"))),
                new Document("$match", new Document("total", new Document("$gt", 100)))),
                false, REGISTRY);
        assertThat(eval(groupHaving)).extracting(Finding::ruleId)
                .doesNotContain(MongoStageOrderRule.RULE_ID);

        MongoOperationInfo unwindMatch = analyzer.analyzeAggregateOp("app", "orders", List.of(
                new Document("$unwind", "$items"),
                new Document("$match", new Document("items.sku", "SKU-1"))),
                false, REGISTRY);
        assertThat(eval(unwindMatch)).extracting(Finding::ruleId)
                .doesNotContain(MongoStageOrderRule.RULE_ID);

        // H13: Shared BSON node budget across pipeline stages + Object[] traversal prevents DoS bypass
        MongoConfig tight = new MongoConfig(8, 10, false, 1_000, 10, null, null, null);
        BsonAnalyzer tightAnalyzer = new BsonAnalyzer(tight);
        List<Document> manyStages = List.of(
                new Document("$match", new Document("a", 1).append("b", 2)),
                new Document("$match", new Document("c", 3).append("d", 4)),
                new Document("$match", new Document("e", 5).append("f", 6)),
                new Document("$match", new Document("g", 7).append("h", 8)));
        MongoOperationInfo overBudget = tightAnalyzer.analyzeAggregateOp("app", "orders", manyStages, false, REGISTRY);
        assertThat(overBudget.parsed()).isFalse();

        Object[] deepArr = new Object[] { "leaf" };
        for (int i = 0; i < 12; i++) {
            deepArr = new Object[] { deepArr };
        }
        MongoOperationInfo deepObjArray = tightAnalyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "orders", new Document("x", deepArr), null, null, null, false, REGISTRY);
        assertThat(deepObjArray.parsed()).isFalse();
    }
}
