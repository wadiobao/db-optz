package io.github.wadiobao.dboptz.mongo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoNamespace;
import com.mongodb.client.AggregateIterable;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics.Result;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoExplainConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoGuardViolationException;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationKind;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleEngine;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleRegistry;
import io.github.wadiobao.dboptz.mongo.explain.MongoAsyncExplainAnalyzer;
import io.github.wadiobao.dboptz.mongo.internal.BsonAnalyzer;
import io.github.wadiobao.dboptz.mongo.proxy.SmartMongoClientProxy;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.bson.BsonDocument;
import org.bson.Document;
import org.junit.jupiter.api.Test;

/**
 * Core MongoDB Phase P1 security &amp; performance regression suite
 * (domain-specific tenant &amp; AI sandbox P1 tests live in {@code db-optz-pack-saas} and
 * {@code db-optz-pack-ai-sandbox}).
 */
class MongoAuditP1HardeningTest {

    @Test
    void secP1_1_and_2_runCommandExplainServerJsAndLetVariablesJsAreBlocked() {
        MongoRuleEngine engine = createEngine(MongoConfig.defaults(), null);
        MongoClient client = SmartMongoClientProxy.wrap(stubClient("app", "orders"), engine);
        MongoDatabase db = client.getDatabase("app");
        MongoCollection<Document> orders = db.getCollection("orders");

        // SEC-P1-1: runCommand({explain: {find: "orders", filter: {$where: "true"}}}) -> blocked!
        Document explainCmd = new Document("explain",
                new Document("find", "orders").append("filter", new Document("$where", "true")));
        assertThatThrownBy(() -> db.runCommand(explainCmd))
                .isInstanceOf(MongoGuardViolationException.class)
                .satisfies(e -> assertThat(((MongoGuardViolationException) e).getRuleId())
                        .isEqualTo("MONGO_GUARD_NO_SERVER_JS"));

        // SEC-P1-2: FindIterable.let(...) with $function JS -> blocked!
        assertThatThrownBy(() -> orders.find(Filters.eq("sku", "A"))
                .let(new Document("x", new Document("$function", new Document("body", "function(){return 1;}"))))
                .first())
                .isInstanceOf(MongoGuardViolationException.class)
                .satisfies(e -> assertThat(((MongoGuardViolationException) e).getRuleId())
                        .isEqualTo("MONGO_GUARD_NO_SERVER_JS"));

        // AggregateIterable.let(...) with $accumulator JS -> blocked!
        assertThatThrownBy(() -> orders.aggregate(List.of(Aggregates.match(Filters.eq("sku", "A"))))
                .let(new Document("y", new Document("$accumulator", new Document("init", "..."))))
                .first())
                .isInstanceOf(MongoGuardViolationException.class);
    }

    @Test
    void secP1_4_and_6_multiKeyTautologiesAndPreCodecDagBudget() {
        MongoConfig cfg = MongoConfig.defaults();
        MongoRuleEngine engine = createEngine(cfg, null);
        BsonAnalyzer analyzer = new BsonAnalyzer(cfg);

        // SEC-P1-4: multi-key tautology conjunction + $nin:[] + $expr:$ne:[1,2]
        List<Document> tautologies = List.of(
                new Document("_id", new Document("$exists", true)).append("$expr", true),
                new Document("a", new Document("$nin", List.of())),
                new Document("_id", new Document("$not", new Document("$eq", null))),
                new Document("$jsonSchema", new Document("bsonType", "object")),
                new Document("$expr", new Document("$ne", List.of(1, 2))),
                new Document("$expr", new Document("$and", List.of())));
        for (Document t : tautologies) {
            assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeFilterOp(
                    MongoOperationKind.DELETE_MANY, "app", "other", t, null, null, null, false, null), null))
                    .as("Expected tautology to be blocked: %s", t.toJson())
                    .isInstanceOf(MongoGuardViolationException.class);
        }

        // SEC-P1-6: Exponential DAG of depth 20 (< maxDepth=32) must hit pre-codec node budget (TOO_COMPLEX)!
        Document leaf = new Document("v", 1);
        Document cur = leaf;
        for (int i = 0; i < 20; i++) {
            cur = new Document("l", cur).append("r", cur);
        }
        MongoOperationInfo dagOp = analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "other", cur, null, null, null, false, null);
        assertThat(dagOp.parseStatus()).isEqualTo(ParseStatus.TOO_COMPLEX);
    }

    @Test
    void perfP1_1_asyncExplainRunsTrueParallelWorkersWhenMaxConcurrentIsTwo() throws Exception {
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        List<Result> metrics = new CopyOnWriteArrayList<>();

        CountDownLatch bothEntered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        BsonDocument okPlan = BsonDocument.parse("""
                { "queryPlanner": { "winningPlan": { "stage": "IXSCAN" } } }
                """);

        MongoDatabase rawDb = (MongoDatabase) Proxy.newProxyInstance(
                MongoDatabase.class.getClassLoader(),
                new Class<?>[] {MongoDatabase.class},
                (p, m, a) -> {
                    if ("runCommand".equals(m.getName())) {
                        bothEntered.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return okPlan;
                    }
                    return null;
                });

        MongoExplainConfig cfg = new MongoExplainConfig(
                true, 1.0, 10, 2, 16, Duration.ofSeconds(1), Duration.ofMinutes(5), 100);
        try (MongoAsyncExplainAnalyzer explain = new MongoAsyncExplainAnalyzer(
                publisher, cfg, metrics::add, OptzCacheFactory.defaultFactory())) {
            BsonDocument cmd = BsonDocument.parse("""
                    { "find": "orders", "filter": {} }
                    """);
            assertThat(explain.submitIfEligible(rawDb, "orders", cmd, "shape-1")).isTrue();
            assertThat(explain.submitIfEligible(rawDb, "orders", cmd, "shape-2")).isTrue();
            // Both workers MUST enter concurrently (proves corePoolSize=maxConcurrent=2, not pinned to 1!)
            assertThat(bothEntered.await(3, TimeUnit.SECONDS)).isTrue();
            // 3rd concurrent submit dropped by semaphore BEFORE burning rate-limit quota
            assertThat(explain.submitIfEligible(rawDb, "orders", cmd, "shape-3")).isFalse();
            release.countDown();
        }
        assertThat(metrics).contains(Result.SUBMITTED, Result.DROPPED_BUSY);
    }

    private static MongoRuleEngine createEngine(MongoConfig cfg, MongoAsyncExplainAnalyzer explain) {
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        MongoRuleRegistry registry = MongoRuleRegistry.fromConfig(cfg, false, List.of());
        return new MongoRuleEngine(
                cfg, registry, new ModeResolver(Mode.ENFORCE, Map.of()), new RuntimeControl(true, false),
                publisher, EvaluationMetrics.NOOP, null, explain);
    }

    @SuppressWarnings("unchecked")
    private static MongoClient stubClient(String dbName, String collName) {
        ClassLoader cl = MongoAuditP1HardeningTest.class.getClassLoader();
        FindIterable<Document> findIter = (FindIterable<Document>) Proxy.newProxyInstance(
                cl, new Class<?>[] {FindIterable.class}, (p, m, a) ->
                        m.getReturnType().isAssignableFrom(FindIterable.class) ? p : defaultReturn(m));
        AggregateIterable<Document> aggIter = (AggregateIterable<Document>) Proxy.newProxyInstance(
                cl, new Class<?>[] {AggregateIterable.class}, (p, m, a) ->
                        m.getReturnType().isAssignableFrom(AggregateIterable.class) ? p : defaultReturn(m));
        MongoCollection<Document> coll = (MongoCollection<Document>) Proxy.newProxyInstance(
                cl, new Class<?>[] {MongoCollection.class}, (p, m, a) -> switch (m.getName()) {
                    case "getNamespace" -> new MongoNamespace(dbName, collName);
                    case "getCodecRegistry" -> MongoClientSettings.getDefaultCodecRegistry();
                    case "find" -> findIter;
                    case "aggregate" -> aggIter;
                    default -> m.getName().startsWith("with") ? p : defaultReturn(m);
                });
        MongoDatabase db = (MongoDatabase) Proxy.newProxyInstance(
                cl, new Class<?>[] {MongoDatabase.class}, (p, m, a) -> switch (m.getName()) {
                    case "getName" -> dbName;
                    case "getCodecRegistry" -> MongoClientSettings.getDefaultCodecRegistry();
                    case "getCollection" -> coll;
                    default -> m.getName().startsWith("with") ? p : defaultReturn(m);
                });
        return (MongoClient) Proxy.newProxyInstance(
                cl, new Class<?>[] {MongoClient.class}, (p, m, a) -> switch (m.getName()) {
                    case "getDatabase" -> db;
                    case "getCodecRegistry" -> MongoClientSettings.getDefaultCodecRegistry();
                    default -> defaultReturn(m);
                });
    }

    private static Object defaultReturn(Method m) {
        if ("hashCode".equals(m.getName())) {
            return System.identityHashCode(m);
        }
        if ("equals".equals(m.getName())) {
            return Boolean.FALSE;
        }
        if ("toString".equals(m.getName())) {
            return "StubMongoP1";
        }
        Class<?> rt = m.getReturnType();
        if (rt == boolean.class) {
            return Boolean.FALSE;
        }
        if (rt == int.class) {
            return 0;
        }
        if (rt == long.class) {
            return 0L;
        }
        return null;
    }
}
