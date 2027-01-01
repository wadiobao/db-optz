package io.github.wadiobao.dboptz.mongo.explain;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.MongoClientSettings;
import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics;
import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoExplainConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationKind;
import io.github.wadiobao.dboptz.mongo.api.MongoSortField;
import io.github.wadiobao.dboptz.mongo.internal.BsonAnalyzer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.codecs.configuration.CodecRegistry;
import org.junit.jupiter.api.Test;

class MongoEsrAndCoveredExplainTest {

    private final CodecRegistry codecs = MongoClientSettings.getDefaultCodecRegistry();
    private final BsonAnalyzer analyzer = new BsonAnalyzer(MongoConfig.defaults());

    @Test
    void bsonAnalyzerExtractsEsrFieldsSortLookupsAndPipelineFlags() {
        MongoOperationInfo findOp = analyzer.analyzeFilterOp(
                MongoOperationKind.FIND,
                "shop",
                "orders",
                new Document("tenantId", "t1")
                        .append("status", "PAID")
                        .append("amount", new Document("$gte", 100))
                        .append("channel", new Document("$ne", "TEST")),
                new Document("status", 1).append("amount", 1),
                new Document("createdAt", -1),
                null, 50, null, false, false, codecs);

        assertThat(findOp.equalityFilterFields()).containsExactlyInAnyOrder("tenantId", "status");
        assertThat(findOp.rangeFilterFields()).containsExactly("amount");
        assertThat(findOp.negativeFilterFields()).containsExactly("channel");
        assertThat(findOp.sortFields()).containsExactly(new MongoSortField("createdAt", -1));
        assertThat(findOp.hasOptimizerFlag(MongoOperationInfo.FLAG_HAS_SORT)).isTrue();
        assertThat(findOp.hasOptimizerFlag(MongoOperationInfo.FLAG_EXPLICIT_ID_INCLUDE)).isFalse();
        assertThat(findOp.hasOptimizerFlag(MongoOperationInfo.FLAG_EXPLICIT_ID_EXCLUDE)).isFalse();

        // Pipeline-only $lookup without leading $match + $facet without prior $match + late $match on root field
        MongoOperationInfo aggOp = analyzer.analyzeAggregateOp(
                "shop",
                "orders",
                List.of(
                        new Document("$lookup", new Document("from", "items")
                                .append("let", new Document("oid", "$_id"))
                                .append("pipeline", List.of(new Document("$project", new Document("sku", 1))))
                                .append("as", "orderItems")),
                        new Document("$match", new Document("status", "PAID")),
                        new Document("$facet", new Document("counts", List.of(new Document("$count", "n"))))),
                null, false, false, codecs);

        assertThat(aggOp.hasOptimizerFlag(MongoOperationInfo.FLAG_HAS_LOOKUP)).isTrue();
        assertThat(aggOp.hasOptimizerFlag(MongoOperationInfo.FLAG_PIPELINE_LOOKUP_NO_MATCH)).isTrue();
        assertThat(aggOp.hasOptimizerFlag(MongoOperationInfo.FLAG_LATE_MATCH_AFTER_LOOKUP_OR_UNWIND)).isTrue();
        assertThat(aggOp.lookupRefs()).hasSize(1);
        assertThat(aggOp.lookupRefs().get(0).fromCollection()).isEqualTo("items");

        // MongoDB 5+ localField+foreignField+pipeline $lookup MUST NOT flag FLAG_PIPELINE_LOOKUP_NO_MATCH
        MongoOperationInfo safeLookup = analyzer.analyzeAggregateOp(
                "shop",
                "orders",
                List.of(
                        new Document("$match", new Document("tenantId", "t1")),
                        new Document("$lookup", new Document("from", "items")
                                .append("localField", "_id")
                                .append("foreignField", "orderId")
                                .append("pipeline", List.of(new Document("$project", new Document("sku", 1))))
                                .append("as", "orderItems"))),
                null, false, false, codecs);
        assertThat(safeLookup.hasOptimizerFlag(MongoOperationInfo.FLAG_PIPELINE_LOOKUP_NO_MATCH)).isFalse();
    }

    @Test
    void synthesizesMongoEsrDdlDetectsEsrViolationAndMissingIdExclusion() {
        Clock clock = Clock.fixed(Instant.ofEpochSecond(1_700_000_000L), ZoneId.of("UTC"));
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of());

        try (MongoAsyncExplainAnalyzer explain = new MongoAsyncExplainAnalyzer(
                publisher, MongoExplainConfig.DISABLED, ExplainMetrics.NOOP, clock, null)) {

            MongoOperationInfo op = analyzer.analyzeFilterOp(
                    MongoOperationKind.FIND,
                    "shop",
                    "orders",
                    new Document("tenantId", "t1").append("amount", new Document("$gt", 50)),
                    new Document("tenantId", 1).append("amount", 1),
                    new Document("createdAt", -1),
                    null, 20, null, false, false, codecs);

            // 1. COLLSCAN -> enriched with concrete ESR createIndex DDL (E -> S -> R)
            BsonDocument collscanExplain = BsonDocument.parse("""
                    {
                      "queryPlanner": {
                        "winningPlan": {
                          "stage": "COLLSCAN"
                        }
                      }
                    }
                    """);
            List<Finding> collFindings = explain.analyzeExplainDocument("orders", collscanExplain, op, "fp-1");
            assertThat(collFindings).anySatisfy(f -> {
                assertThat(f.ruleId()).isEqualTo(MongoAsyncExplainAnalyzer.RULE_COLLSCAN);
                assertThat(f.suggestion())
                        .contains("db.orders.createIndex({ \"tenantId\": 1, \"createdAt\": -1, \"amount\": 1 })");
            });

            // 2. SORT over IXSCAN whose keyPattern puts range (amount) before sort (createdAt) -> MONGO_OPT_ESR_VIOLATION
            BsonDocument esrBadExplain = BsonDocument.parse("""
                    {
                      "queryPlanner": {
                        "winningPlan": {
                          "stage": "SORT",
                          "inputStage": {
                            "stage": "FETCH",
                            "inputStage": {
                              "stage": "IXSCAN",
                              "keyPattern": { "tenantId": 1, "amount": 1, "createdAt": -1 }
                            }
                          }
                        }
                      }
                    }
                    """);
            List<Finding> esrFindings = explain.analyzeExplainDocument("orders", esrBadExplain, op, "fp-2");
            assertThat(esrFindings).anySatisfy(f -> {
                assertThat(f.ruleId()).isEqualTo(MongoAsyncExplainAnalyzer.RULE_ESR_VIOLATION);
                assertThat(f.severity()).isEqualTo(Severity.WARN);
                assertThat(f.suggestion())
                        .contains("db.orders.createIndex({ \"tenantId\": 1, \"createdAt\": -1, \"amount\": 1 })");
            });

            // 3. FETCH (no residual filter) over IXSCAN covering projected fields, missing _id: 0 -> MONGO_OPT_UNCOVERED_MISSING_ID_EXCLUSION
            BsonDocument fetchOverIxscan = BsonDocument.parse("""
                    {
                      "queryPlanner": {
                        "winningPlan": {
                          "stage": "PROJECTION_SIMPLE",
                          "inputStage": {
                            "stage": "FETCH",
                            "inputStage": {
                              "stage": "IXSCAN",
                              "keyPattern": { "tenantId": 1, "amount": 1 }
                            }
                          }
                        }
                      }
                    }
                    """);
            List<Finding> idFindings = explain.analyzeExplainDocument("orders", fetchOverIxscan, op, "fp-3");
            assertThat(idFindings).anySatisfy(f -> {
                assertThat(f.ruleId()).isEqualTo(MongoAsyncExplainAnalyzer.RULE_UNCOVERED_MISSING_ID_EXCLUSION);
                assertThat(f.severity()).isEqualTo(Severity.INFO);
                assertThat(f.suggestion()).contains("_id: 0");
            });

            // 4. Guardrail: explicit { _id: 1 } MUST NOT trigger MONGO_OPT_UNCOVERED_MISSING_ID_EXCLUSION
            MongoOperationInfo explicitId = analyzer.analyzeFilterOp(
                    MongoOperationKind.FIND, "shop", "orders",
                    new Document("tenantId", "t1"),
                    new Document("_id", 1).append("tenantId", 1).append("amount", 1),
                    null, null, 20, null, false, false, codecs);
            assertThat(explain.analyzeExplainDocument("orders", fetchOverIxscan, explicitId, "fp-4"))
                    .noneMatch(f -> f.ruleId().equals(MongoAsyncExplainAnalyzer.RULE_UNCOVERED_MISSING_ID_EXCLUSION));

            // 5. Guardrail: FETCH with residual filter MUST NOT trigger MONGO_OPT_UNCOVERED_MISSING_ID_EXCLUSION
            BsonDocument fetchWithFilter = BsonDocument.parse("""
                    {
                      "queryPlanner": {
                        "winningPlan": {
                          "stage": "FETCH",
                          "filter": { "notes": { "$eq": "vip" } },
                          "inputStage": {
                            "stage": "IXSCAN",
                            "keyPattern": { "tenantId": 1, "amount": 1 }
                          }
                        }
                      }
                    }
                    """);
            assertThat(explain.analyzeExplainDocument("orders", fetchWithFilter, op, "fp-5"))
                    .noneMatch(f -> f.ruleId().equals(MongoAsyncExplainAnalyzer.RULE_UNCOVERED_MISSING_ID_EXCLUSION));

            // 6. Guardrail: already PROJECTION_COVERED MUST NOT trigger
            BsonDocument coveredExplain = BsonDocument.parse("""
                    {
                      "queryPlanner": {
                        "winningPlan": {
                          "stage": "PROJECTION_COVERED",
                          "inputStage": {
                            "stage": "IXSCAN",
                            "keyPattern": { "tenantId": 1, "amount": 1 }
                          }
                        }
                      }
                    }
                    """);
            assertThat(explain.analyzeExplainDocument("orders", coveredExplain, op, "fp-6"))
                    .noneMatch(f -> f.ruleId().equals(MongoAsyncExplainAnalyzer.RULE_UNCOVERED_MISSING_ID_EXCLUSION));

            // 7. Audit guardrail: multikey IXSCAN (isMultiKey: true) can NEVER be covered -> MUST NOT trigger
            BsonDocument multikeyExplain = BsonDocument.parse("""
                    {
                      "queryPlanner": {
                        "winningPlan": {
                          "stage": "FETCH",
                          "inputStage": {
                            "stage": "IXSCAN",
                            "isMultiKey": true,
                            "keyPattern": { "tenantId": 1, "amount": 1 }
                          }
                        }
                      }
                    }
                    """);
            assertThat(explain.analyzeExplainDocument("orders", multikeyExplain, op, "fp-7"))
                    .noneMatch(f -> f.ruleId().equals(MongoAsyncExplainAnalyzer.RULE_UNCOVERED_MISSING_ID_EXCLUSION));

            // 8. Audit ESR correctness: multi-value $in with sort() MUST go after Sort (E -> S -> R)
            MongoOperationInfo multiInSort = analyzer.analyzeFilterOp(
                    MongoOperationKind.FIND, "shop", "orders",
                    new Document("tenantId", "t1")
                            .append("status", new Document("$in", List.of("PENDING", "PAID"))),
                    null,
                    new Document("createdAt", -1),
                    null, 20, null, false, false, codecs);
            assertThat(MongoAsyncExplainAnalyzer.suggestEsrIndexDdl("orders", multiInSort))
                    .isPresent()
                    .get()
                    .isEqualTo("db.orders.createIndex({ \"tenantId\": 1, \"createdAt\": -1, \"status\": 1 })");

            // 9. Audit dedupe separation: unsorted vs sorted queries with same filter produce distinct dedupe keys
            MongoOperationInfo unsorted = analyzer.analyzeFilterOp(
                    MongoOperationKind.FIND, "shop", "orders",
                    new Document("tenantId", "t1"), null, null, null, 20, null, false, false, codecs);
            MongoOperationInfo sorted = analyzer.analyzeFilterOp(
                    MongoOperationKind.FIND, "shop", "orders",
                    new Document("tenantId", "t1"), null, new Document("createdAt", -1), null, 20, null, false, false, codecs);
            assertThat(MongoAsyncExplainAnalyzer.dedupeKeyFor(unsorted.shapeFingerprint(), unsorted))
                    .isNotEqualTo(MongoAsyncExplainAnalyzer.dedupeKeyFor(sorted.shapeFingerprint(), sorted));

            // 10. M7: Hashed keyPattern, computed projection { tenantId: "$other" }, and dotted projection
            //     must NOT emit false MONGO_OPT_UNCOVERED_MISSING_ID_EXCLUSION
            BsonDocument hashedExplain = BsonDocument.parse("""
                    {
                      "queryPlanner": {
                        "winningPlan": {
                          "stage": "FETCH",
                          "inputStage": {
                            "stage": "IXSCAN",
                            "keyPattern": { "tenantId": "hashed" }
                          }
                        }
                      }
                    }
                    """);
            assertThat(explain.analyzeExplainDocument("orders", hashedExplain, op, "fp-hashed"))
                    .noneMatch(f -> f.ruleId().equals(MongoAsyncExplainAnalyzer.RULE_UNCOVERED_MISSING_ID_EXCLUSION));

            MongoOperationInfo computedProj = analyzer.analyzeFilterOp(
                    MongoOperationKind.FIND, "shop", "orders",
                    new Document("tenantId", "t1"),
                    new Document("tenantId", "$otherField").append("amount", 1),
                    null, null, 20, null, false, false, codecs);
            assertThat(explain.analyzeExplainDocument("orders", fetchOverIxscan, computedProj, "fp-computed"))
                    .noneMatch(f -> f.ruleId().equals(MongoAsyncExplainAnalyzer.RULE_UNCOVERED_MISSING_ID_EXCLUSION));

            MongoOperationInfo dottedProj = analyzer.analyzeFilterOp(
                    MongoOperationKind.FIND, "shop", "orders",
                    new Document("tenantId", "t1"),
                    new Document("addr.city", 1),
                    null, null, 20, null, false, false, codecs);
            BsonDocument dottedExplain = BsonDocument.parse("""
                    {
                      "queryPlanner": {
                        "winningPlan": {
                          "stage": "FETCH",
                          "inputStage": {
                            "stage": "IXSCAN",
                            "keyPattern": { "addr.city": 1 }
                          }
                        }
                      }
                    }
                    """);
            assertThat(explain.analyzeExplainDocument("orders", dottedExplain, dottedProj, "fp-dotted"))
                    .noneMatch(f -> f.ruleId().equals(MongoAsyncExplainAnalyzer.RULE_UNCOVERED_MISSING_ID_EXCLUSION));
        }
    }
}
