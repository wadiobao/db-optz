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
import com.mongodb.client.model.UpdateOptions;
import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.ExplainMetrics.Result;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzTenantContext;
import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.cache.OptzCacheFactory;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig.AiSandboxConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig.TenantConfig;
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
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.BsonDocument;
import org.bson.Document;
import org.junit.jupiter.api.Test;

/**
 * Regression suite covering Phase P1 security and performance/concurrency audit findings
 * (SEC-P1-1..6 and PERF-P1-1..3; SEC-P1-7 is verified in DbOptzMongoAutoConfigurationTest).
 */
class MongoAuditP1HardeningTest {

    @Test
    void secP1_1_and_2_runCommandExplainBlindOracleAndLetVariablesJsAreBlocked() {
        TenantConfig tenant = new TenantConfig(
                true, "tenantId", List.of("orders"), List.of(),
                false, true, false, true, true, true);
        MongoRuleEngine engine = createEngine(MongoConfig.defaults().withTenant(tenant), null);
        MongoClient client = SmartMongoClientProxy.wrap(stubClient("app", "orders"), engine);
        MongoDatabase db = client.getDatabase("app");
        MongoCollection<Document> orders = db.getCollection("orders");

        try (OptzTenantContext.Scope ignored = OptzTenantContext.open("t1")) {
            // SEC-P1-1: runCommand({explain: {find: "orders", filter: {secret: "x"}}}) omits verbosity & tenantId -> blocked!
            Document explainCmd = new Document("explain",
                    new Document("find", "orders").append("filter", new Document("secret", "x")));
            assertThatThrownBy(() -> db.runCommand(explainCmd))
                    .isInstanceOf(MongoGuardViolationException.class);

            // SEC-P1-2: FindIterable.let(...) with $function JS -> blocked!
            assertThatThrownBy(() -> orders.find(Filters.eq("tenantId", "t1"))
                    .let(new Document("x", new Document("$function", new Document("body", "function(){return 1;}"))))
                    .first())
                    .isInstanceOf(MongoGuardViolationException.class)
                    .satisfies(e -> assertThat(((MongoGuardViolationException) e).getRuleId())
                            .isEqualTo("MONGO_GUARD_NO_SERVER_JS"));

            // AggregateIterable.let(...) with $accumulator JS -> blocked!
            assertThatThrownBy(() -> orders.aggregate(List.of(Aggregates.match(Filters.eq("tenantId", "t1"))))
                    .let(new Document("y", new Document("$accumulator", new Document("init", "..."))))
                    .first())
                    .isInstanceOf(MongoGuardViolationException.class);
        }
    }

    @Test
    void secP1_3_aiSandboxBlocks64BitLimitTruncationEarlyLimitAmplificationFacetStageOverflowAndCollectionlessAgg() {
        AiSandboxConfig ai = new AiSandboxConfig(
                true, List.of("orders"), List.of(), List.of(), 100, 500, 3, 2);
        MongoConfig cfg = MongoConfig.defaults().withAiSandbox(ai);
        MongoRuleEngine engine = createEngine(cfg, null);
        BsonAnalyzer analyzer = new BsonAnalyzer(cfg);

        // 1. 64-bit $limit: 4294967297L must NOT truncate to 1!
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeAggregateOp(
                "app", "orders", List.of(new Document("$limit", 4294967297L)), false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("maxRows");

        // 2. Early $limit followed by $unwind invalidates limit -> blocked!
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeAggregateOp(
                "app", "orders", List.of(Aggregates.limit(1), new Document("$unwind", "$items")), false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("limit");

        // 3. $facet hiding 4 inner stages exceeds maxPipelineStages=3 -> blocked!
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeAggregateOp(
                "app", "orders", List.of(
                        new Document("$facet", new Document("a", List.of(
                                Aggregates.limit(5), Aggregates.limit(5), Aggregates.limit(5), Aggregates.limit(5)))),
                        Aggregates.limit(5)), false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("stages");

        // 4. Collection-less db.aggregate with $changeStream or empty allowedCollections -> blocked!
        MongoConfig openAi = MongoConfig.defaults().withAiSandbox(
                new AiSandboxConfig(true, List.of(), List.of(), List.of(), 100, 500, 5, 2));
        MongoRuleEngine openEngine = createEngine(openAi, null);
        BsonAnalyzer openAnalyzer = new BsonAnalyzer(openAi);
        assertThatThrownBy(() -> openEngine.evaluate(openAnalyzer.analyzeAggregateOp(
                "app", "", List.of(new Document("$listCatalog", new Document()), Aggregates.limit(5)), false, null), null))
                .isInstanceOf(MongoGuardViolationException.class);
    }

    @Test
    void secP1_4_5_6_multiKeyTautologiesNestedTenantUpsertInDropDbAndPreCodecDagBudget() {
        TenantConfig nestedTenant = new TenantConfig(
                true, "meta.tenantId", List.of("orders"), List.of(),
                false, true, true, true, true, true);
        MongoConfig cfg = MongoConfig.defaults().withTenant(nestedTenant);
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

        try (OptzTenantContext.Scope ignored = OptzTenantContext.open("t1")) {
            // SEC-P1-5 (1): nested tenantField "meta.tenantId" parent overwrite "$set: {meta: ...}" blocked!
            assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeUpdateOp(
                    MongoOperationKind.UPDATE_ONE, "app", "orders",
                    Filters.eq("meta.tenantId", "t1"),
                    new Document("$set", new Document("meta", new Document("tenantId", "t2"))),
                    null, null, false, false, null), null))
                    .isInstanceOf(MongoGuardViolationException.class)
                    .hasMessageContaining("tampering");

            // Nested document insert with matching meta.tenantId allowed; mismatched blocked
            engine.evaluate(analyzer.analyzeInsertOp(MongoOperationKind.INSERT_ONE, "app", "orders",
                    List.of(new Document("meta", new Document("tenantId", "t1"))), null), null);
            assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeInsertOp(
                    MongoOperationKind.INSERT_ONE, "app", "orders",
                    List.of(new Document("meta", new Document("tenantId", "t2"))), null), null))
                    .isInstanceOf(MongoGuardViolationException.class);

            // SEC-P1-5 (2): upsert=true with $in filter without $setOnInsert -> blocked!
            assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeUpdateOp(
                    MongoOperationKind.UPDATE_ONE, "app", "orders",
                    Filters.in("meta.tenantId", "t1", "t1"),
                    new Document("$set", new Document("status", "NEW")),
                    null, null, true, false, null), null))
                    .isInstanceOf(MongoGuardViolationException.class)
                    .hasMessageContaining("Upsert");

            // SEC-P1-5 (3 & 4): DROP_DATABASE, runCommand({renameCollection:"app.orders"}), runCommand({bulkWrite:1}) -> blocked!
            assertThatThrownBy(() -> engine.evaluate(
                    analyzer.analyzeSimpleOp(MongoOperationKind.DROP_DATABASE, "app", ""), null))
                    .isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeRunCommand(
                    "app", new Document("renameCollection", "app.orders").append("to", "app.public_orders"), null), null))
                    .isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeRunCommand(
                    "app", new Document("bulkWrite", 1).append("ops", List.of()), null), null))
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
