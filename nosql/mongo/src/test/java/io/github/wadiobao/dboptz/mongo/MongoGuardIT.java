package io.github.wadiobao.dboptz.mongo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.DeleteManyModel;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.InsertOneModel;
import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzTenantContext;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig.TenantConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoExplainConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoGuardViolationException;
import io.github.wadiobao.dboptz.mongo.engine.MongoOperationTracker;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleEngine;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleRegistry;
import io.github.wadiobao.dboptz.mongo.explain.MongoAsyncExplainAnalyzer;
import io.github.wadiobao.dboptz.mongo.proxy.SmartMongoClientProxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.testcontainers.mongodb.MongoDBContainer;

/**
 * End-to-end integration test against real MongoDB 7 via Testcontainers 2.x (runs in {@code mvn verify}).
 */
class MongoGuardIT {

    @Test
    void enforcesRealMongo7GuardsAntiIdorAndDetectsRealCollscan() throws Exception {
        String image = System.getenv().getOrDefault("DBOPTZ_MONGO_IMAGE", "mongo:7");
        try (MongoDBContainer mongo = new MongoDBContainer(image)) {
            mongo.start();

            OptzFindingRecorder recorder = new OptzFindingRecorder();
            FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
            ModeResolver resolver = new ModeResolver(Mode.ENFORCE, Map.of());
            RuntimeControl rc = new RuntimeControl(true, false);

            TenantConfig tenantCfg = new TenantConfig(
                    true, "tenantId", List.of("orders"), List.of(),
                    false, true, false, true, true, true);
            MongoExplainConfig explainCfg = new MongoExplainConfig(
                    true, 1.0, 60, 2, 32, Duration.ofSeconds(2), Duration.ofMinutes(5), 100);
            MongoConfig cfg = MongoConfig.defaults().withTenant(tenantCfg).withExplain(explainCfg);

            try (MongoClient rawClient = MongoClients.create(mongo.getReplicaSetUrl());
                    MongoAsyncExplainAnalyzer explain = new MongoAsyncExplainAnalyzer(
                            publisher, explainCfg, ExplainMetrics.NOOP, OptzCacheFactory.defaultFactory())) {

                MongoRuleRegistry registry = MongoRuleRegistry.fromConfig(cfg, false, List.of());
                MongoOperationTracker tracker = new MongoOperationTracker(10, resolver, rc, publisher);
                MongoRuleEngine engine = new MongoRuleEngine(
                        cfg, registry, resolver, rc, publisher, EvaluationMetrics.NOOP, tracker, explain);

                MongoClient guarded = SmartMongoClientProxy.wrap(rawClient, engine);
                MongoDatabase db = guarded.getDatabase("itdb");
                MongoCollection<Document> orders = db.getCollection("orders");

                try (OptzTenantContext.Scope ignored = OptzTenantContext.open("tenant-A")) {
                    // 1. Valid insert & read
                    orders.insertOne(new Document("tenantId", "tenant-A").append("sku", "BOOK-1"));
                    Document found = orders.find(Filters.and(
                            Filters.eq("tenantId", "tenant-A"), Filters.eq("sku", "BOOK-1"))).first();
                    assertThat(found).isNotNull();
                    assertThat(found.getString("sku")).isEqualTo("BOOK-1");

                    // 2. Async QUERY_PLANNER explain should detect real COLLSCAN on unindexed 'orders'
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (recorder.findings().stream()
                            .noneMatch(f -> MongoAsyncExplainAnalyzer.RULE_COLLSCAN.equals(f.ruleId()))
                            && System.nanoTime() < deadline) {
                        Thread.sleep(50);
                    }
                    assertThat(recorder.findings())
                            .anyMatch(f -> MongoAsyncExplainAnalyzer.RULE_COLLSCAN.equals(f.ruleId()));

                    // 3. IDOR cross-tenant read -> blocked before hitting MongoDB
                    assertThatThrownBy(() -> orders.find(Filters.eq("tenantId", "tenant-B")).first())
                            .isInstanceOf(MongoGuardViolationException.class)
                            .hasMessageContaining("IDOR");

                    // 4. Empty filter deleteMany -> blocked
                    assertThatThrownBy(() -> orders.deleteMany(new Document()))
                            .isInstanceOf(MongoGuardViolationException.class);

                    // 5. Server-side $where -> blocked
                    assertThatThrownBy(() -> orders.find(
                            new Document("tenantId", "tenant-A").append("$where", "true")).first())
                            .isInstanceOf(MongoGuardViolationException.class);

                    // 6. BulkWrite with snuck empty deleteMany -> blocked
                    assertThatThrownBy(() -> orders.bulkWrite(List.of(
                            new InsertOneModel<>(new Document("tenantId", "tenant-A").append("sku", "BOOK-2")),
                            new DeleteManyModel<>(new Document()))))
                            .isInstanceOf(MongoGuardViolationException.class);

                    // 7. Create real compound index -> new distinct query shape uses IXSCAN (no new COLLSCAN)
                    rawClient.getDatabase("itdb").getCollection("orders")
                            .createIndex(Indexes.compoundIndex(Indexes.ascending("tenantId"), Indexes.ascending("sku")));
                    recorder.clear();
                    orders.aggregate(List.of(Aggregates.match(Filters.and(
                            Filters.eq("tenantId", "tenant-A"), Filters.eq("sku", "BOOK-1"))))).first();
                    Thread.sleep(300);
                    assertThat(recorder.findings())
                            .noneMatch(f -> MongoAsyncExplainAnalyzer.RULE_COLLSCAN.equals(f.ruleId()));
                }
            }
        }
    }
}
