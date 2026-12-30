package io.github.wadiobao.dboptz.mongo;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoDatabase;
import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics.Result;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder;
import io.github.wadiobao.dboptz.mongo.api.MongoExplainConfig;
import io.github.wadiobao.dboptz.mongo.explain.MongoAsyncExplainAnalyzer;
import io.github.wadiobao.dboptz.mongo.explain.MongoExplainPlanInspector;
import io.github.wadiobao.dboptz.mongo.explain.MongoExplainPlanInspector.ExplainSignals;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.bson.BsonDocument;
import org.junit.jupiter.api.Test;

class MongoExplainPlanInspectorTest {

    @Test
    void inspectsClassicSbeShardedAndAggregationExplainPlans() {
        // 1. Classic COLLSCAN + SORT
        BsonDocument classic = BsonDocument.parse("""
                {
                  "queryPlanner": {
                    "winningPlan": {
                      "stage": "SORT",
                      "inputStage": { "stage": "COLLSCAN" }
                    }
                  }
                }
                """);
        ExplainSignals s1 = MongoExplainPlanInspector.inspect(classic);
        assertThat(s1.hasCollscan()).isTrue();
        assertThat(s1.hasInMemorySort()).isTrue();

        // 2. MongoDB 7/8 SBE nested queryPlan IXSCAN (clean!)
        BsonDocument sbeClean = BsonDocument.parse("""
                {
                  "queryPlanner": {
                    "winningPlan": {
                      "queryPlan": {
                        "stage": "FETCH",
                        "inputStage": { "stage": "IXSCAN", "keyPattern": { "tenantId": 1 } }
                      }
                    }
                  }
                }
                """);
        ExplainSignals s2 = MongoExplainPlanInspector.inspect(sbeClean);
        assertThat(s2.hasCollscan()).isFalse();
        assertThat(s2.hasInMemorySort()).isFalse();

        // 3. Sharded cluster SHARD_MERGE with COLLSCAN on one shard
        BsonDocument sharded = BsonDocument.parse("""
                {
                  "queryPlanner": {
                    "winningPlan": {
                      "stage": "SHARD_MERGE",
                      "shards": [
                        { "shardName": "s1", "winningPlan": { "stage": "IXSCAN" } },
                        { "shardName": "s2", "winningPlan": { "stage": "COLLSCAN" } }
                      ]
                    }
                  }
                }
                """);
        assertThat(MongoExplainPlanInspector.inspect(sharded).hasCollscan()).isTrue();

        // 4. Aggregation stages[0].$cursor + pipeline $sort
        BsonDocument agg = BsonDocument.parse("""
                {
                  "stages": [
                    { "$cursor": { "queryPlanner": { "winningPlan": { "stage": "COLLSCAN" } } } },
                    { "$sort": { "sortKey": { "createdAt": -1 } } }
                  ]
                }
                """);
        ExplainSignals s4 = MongoExplainPlanInspector.inspect(agg);
        assertThat(s4.hasCollscan()).isTrue();
        assertThat(s4.hasInMemorySort()).isTrue();
    }

    @Test
    void asyncExplainEnforcesFiveGateBackpressureAndPublishesCollscanFinding() throws Exception {
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        List<Result> recordedMetrics = new CopyOnWriteArrayList<>();
        CountDownLatch latch = new CountDownLatch(1);

        MongoExplainConfig cfg = new MongoExplainConfig(
                true, 1.0, 10, 2, 16, Duration.ofMillis(500), Duration.ofMinutes(5), 100);

        BsonDocument collscanPlan = BsonDocument.parse("""
                { "queryPlanner": { "winningPlan": { "stage": "COLLSCAN" } } }
                """);

        MongoDatabase rawDb = (MongoDatabase) Proxy.newProxyInstance(
                MongoDatabase.class.getClassLoader(),
                new Class<?>[] {MongoDatabase.class},
                (p, m, a) -> {
                    if ("runCommand".equals(m.getName())) {
                        BsonDocument cmd = (BsonDocument) a[0];
                        assertThat(cmd.getString("verbosity").getValue()).isEqualTo("queryPlanner");
                        assertThat(cmd.containsKey("maxTimeMS")).isTrue();
                        latch.countDown();
                        return collscanPlan;
                    }
                    return null;
                });

        try (MongoAsyncExplainAnalyzer analyzer = new MongoAsyncExplainAnalyzer(
                publisher, cfg, recordedMetrics::add, OptzCacheFactory.defaultFactory())) {
            BsonDocument findCmd = BsonDocument.parse("""
                    { "find": "orders", "filter": { "status": "OPEN" } }
                    """);
            // First submission accepted
            assertThat(analyzer.submitIfEligible(rawDb, "orders", findCmd, "fp-shape-1")).isTrue();
            // Second submission with same shape dropped by Gate 1 (dedupe)
            assertThat(analyzer.submitIfEligible(rawDb, "orders", findCmd, "fp-shape-1")).isFalse();

            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
            // Brief spin until publisher delivers
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (recorder.findings().isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
        }

        assertThat(recordedMetrics).contains(Result.SUBMITTED, Result.DROPPED_DEDUPE, Result.COLLSCAN);
        assertThat(recorder.findings())
                .anyMatch(f -> MongoAsyncExplainAnalyzer.RULE_COLLSCAN.equals(f.ruleId())
                        && "mongodb".equals(f.engine()));
    }
}
