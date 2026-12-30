package io.github.wadiobao.dboptz.mongo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.ExplainVerbosity;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoNamespace;
import com.mongodb.ReadPreference;
import com.mongodb.client.AggregateIterable;
import com.mongodb.client.DistinctIterable;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCluster;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.MongoIterable;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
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
import io.github.wadiobao.dboptz.mongo.api.MongoConfig.AiSandboxConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig.TenantConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoExplainConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoGuardViolationException;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleEngine;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleRegistry;
import io.github.wadiobao.dboptz.mongo.explain.MongoAsyncExplainAnalyzer;
import io.github.wadiobao.dboptz.mongo.proxy.DbOptzMongoProxy;
import io.github.wadiobao.dboptz.mongo.proxy.SmartMongoClientProxy;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.Test;

/**
 * Regression suite covering all 11 Phase P0 audit findings (SEC-P0-1..10 and PERF-P0-1).
 */
class MongoAuditP0HardeningTest {

    @Test
    void secP0_1_and_2_mongoClusterWithMutatorsStayWrappedAndNoPublicUnwrapExists() {
        assertThat(DbOptzMongoProxy.class.getDeclaredMethods()).isEmpty();

        MongoRuleEngine engine = createEngine(MongoConfig.defaults(), null);
        AtomicInteger calls = new AtomicInteger();
        MongoClient wrapped = SmartMongoClientProxy.wrap(stubClient("app", "orders", calls), engine);

        MongoCluster viaWith = wrapped.withReadPreference(ReadPreference.secondaryPreferred());
        assertThat(SmartMongoClientProxy.isWrapped(viaWith)).isTrue();

        assertThatThrownBy(() -> viaWith.getDatabase("app").getCollection("orders").deleteMany(new Document()))
                .isInstanceOf(MongoGuardViolationException.class)
                .satisfies(e -> assertThat(((MongoGuardViolationException) e).getRuleId())
                        .isEqualTo("MONGO_GUARD_EMPTY_FILTER_WRITE"));
        assertThat(calls.get()).isZero();
    }

    @Test
    void secP0_3_lazyIterablesBlockTryCatchRetryPostEvalMutationNullResetAndMappedEscape() {
        TenantConfig tenant = new TenantConfig(
                true, "tenantId", List.of("orders"), List.of(),
                false, true, false, true, true, true);
        MongoRuleEngine engine = createEngine(MongoConfig.defaults().withTenant(tenant), null);
        MongoClient client = SmartMongoClientProxy.wrap(stubClient("app", "orders", new AtomicInteger()), engine);
        MongoCollection<Document> orders = client.getDatabase("app").getCollection("orders");

        try (OptzTenantContext.Scope ignored = OptzTenantContext.open("t1")) {
            // 1. Try/catch retry on same FindIterable must STILL block!
            FindIterable<Document> bad = orders.find(new Document("$where", "true"));
            assertThatThrownBy(bad::first).isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(() -> bad.into(new ArrayList<>())).isInstanceOf(MongoGuardViolationException.class);

            // 2. Post-evaluation mutation after valid first() must re-evaluate and block!
            FindIterable<Document> mutable = orders.find(Filters.eq("tenantId", "t1"));
            mutable.first();
            mutable.filter(new Document());
            assertThatThrownBy(() -> mutable.into(new ArrayList<>()))
                    .isInstanceOf(MongoGuardViolationException.class);

            // 3. filter(null) desync must clear captured filter and block!
            FindIterable<Document> nullReset = orders.find(Filters.eq("tenantId", "t1")).filter(null);
            assertThatThrownBy(nullReset::first)
                    .isInstanceOf(MongoGuardViolationException.class);

            // 4. map(...) returned MongoIterable must re-evaluate mutated parent!
            FindIterable<Document> forMap = orders.find(Filters.eq("tenantId", "t1"));
            MongoIterable<String> mapped = forMap.map(d -> d.toJson());
            forMap.filter(null);
            assertThatThrownBy(mapped::first)
                    .isInstanceOf(MongoGuardViolationException.class);
        }
    }

    @Test
    void secP0_4_and_5_explainWatchAndDdlOperationsAreInterceptedAndBlocked() {
        TenantConfig tenant = new TenantConfig(
                true, "tenantId", List.of("orders"), List.of(),
                false, true, false, true, true, true);
        AiSandboxConfig ai = new AiSandboxConfig(
                true, List.of("orders"), List.of(), List.of("passwordHash"), 10, 50, 5, 2);
        MongoRuleEngine engine = createEngine(
                MongoConfig.defaults().withTenant(tenant).withAiSandbox(ai).withReadOnly(true), null);
        MongoClient client = SmartMongoClientProxy.wrap(stubClient("app", "orders", new AtomicInteger()), engine);
        MongoDatabase db = client.getDatabase("app");
        MongoCollection<Document> orders = db.getCollection("orders");

        try (OptzTenantContext.Scope ignored = OptzTenantContext.open("t1")) {
            // SEC-P0-4: FindIterable.explain() & explain(EXECUTION_STATS) blocked!
            assertThatThrownBy(() -> orders.find(Filters.eq("tenantId", "t1"))
                    .projection(new Document("sku", 1)).limit(5).explain())
                    .isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(() -> orders.find(new Document("$where", "true"))
                    .explain(ExplainVerbosity.QUERY_PLANNER))
                    .isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(() -> orders.aggregate(List.of(Aggregates.match(Filters.eq("tenantId", "t1"))))
                    .explain(ExplainVerbosity.EXECUTION_STATS))
                    .isInstanceOf(MongoGuardViolationException.class);

            // SEC-P0-5: watch(), renameCollection(), createView(), createCollection(), dropIndexes() blocked!
            assertThatThrownBy(client::watch).isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(db::watch).isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(orders::watch).isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(() -> orders.renameCollection(new MongoNamespace("app", "public_orders")))
                    .isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(() -> db.createView("public_view", "orders", List.of()))
                    .isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(() -> db.createCollection("new_coll"))
                    .isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(orders::dropIndexes).isInstanceOf(MongoGuardViolationException.class);
        }
    }

    @Test
    void secP0_6_7_8_9_runCommandMultiEntryReplacementUpdatePipelineProjectAndOutMergeAreBlocked() {
        TenantConfig tenant = new TenantConfig(
                true, "tenantId", List.of("orders"), List.of(),
                false, true, false, true, true, true);
        MongoRuleEngine engine = createEngine(MongoConfig.defaults().withTenant(tenant), null);
        MongoClient client = SmartMongoClientProxy.wrap(stubClient("app", "orders", new AtomicInteger()), engine);
        MongoDatabase db = client.getDatabase("app");
        MongoCollection<Document> orders = db.getCollection("orders");

        try (OptzTenantContext.Scope ignored = OptzTenantContext.open("t1")) {
            // SEC-P0-6: runCommand({delete}) item #1 valid, item #2 unscoped -> MUST BLOCK!
            Document multiDelete = new Document("delete", "orders")
                    .append("deletes", List.of(
                            new Document("q", new Document("tenantId", "t1")).append("limit", 0),
                            new Document("q", new Document("status", "ACTIVE")).append("limit", 0)));
            assertThatThrownBy(() -> db.runCommand(multiDelete))
                    .isInstanceOf(MongoGuardViolationException.class);

            // SEC-P0-7: runCommand({update}) replacement doc & findAndModify pipeline array -> MUST BLOCK!
            Document replUpdate = new Document("update", "orders")
                    .append("updates", List.of(new Document("q", new Document("tenantId", "t1"))
                            .append("u", new Document("tenantId", "t2").append("amount", 1))));
            assertThatThrownBy(() -> db.runCommand(replUpdate))
                    .isInstanceOf(MongoGuardViolationException.class);

            Document famPipeline = new Document("findAndModify", "orders")
                    .append("query", new Document("tenantId", "t1").append("_id", 1))
                    .append("update", List.of(new Document("$set", new Document("tenantId", "t2"))));
            assertThatThrownBy(() -> db.runCommand(famPipeline))
                    .isInstanceOf(MongoGuardViolationException.class);

            // SEC-P0-8: updateOne pipeline $project stripping or hijacking tenantId -> MUST BLOCK!
            assertThatThrownBy(() -> orders.updateOne(
                    Filters.eq("tenantId", "t1"),
                    List.of(new Document("$project", new Document("tenantId", 0)))))
                    .isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(() -> orders.updateOne(
                    Filters.eq("tenantId", "t1"),
                    List.of(new Document("$project", new Document("tenantId", new Document("$literal", "t2"))))))
                    .isInstanceOf(MongoGuardViolationException.class);

            // SEC-P0-9: $out & $merge targeting protected 'orders' -> MUST BLOCK!
            assertThatThrownBy(() -> orders.aggregate(List.of(
                    Aggregates.match(Filters.eq("tenantId", "t1")),
                    Aggregates.out("orders"))).toCollection())
                    .isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(() -> db.getCollection("public_data").aggregate(List.of(
                    new Document("$merge", new Document("into", "orders")))).toCollection())
                    .isInstanceOf(MongoGuardViolationException.class);
        }
    }

    @Test
    void secP0_10_aiSandboxDeniedFieldsBlocksNoProjectionExclusionAliasFilterOracleAndDistinct() {
        AiSandboxConfig ai = new AiSandboxConfig(
                true, List.of("users"), List.of(), List.of("passwordHash", "*_secret"), 20, 100, 5, 1);
        MongoRuleEngine engine = createEngine(MongoConfig.defaults().withAiSandbox(ai), null);
        MongoClient client = SmartMongoClientProxy.wrap(stubClient("app", "users", new AtomicInteger()), engine);
        MongoCollection<Document> users = client.getDatabase("app").getCollection("users");

        // 1. No projection -> blocked
        assertThatThrownBy(() -> users.find(new Document()).limit(5).first())
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("inclusion projection");

        // 2. Exclusion projection -> blocked
        assertThatThrownBy(() -> users.find(new Document()).projection(new Document("_id", 0)).limit(5).first())
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("inclusion projection");

        // 3. Aggregation $project aliasing "$passwordHash" -> blocked
        assertThatThrownBy(() -> users.aggregate(List.of(
                new Document("$project", new Document("safe", "$passwordHash")),
                Aggregates.limit(5))).first())
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("passwordHash");

        // 4. Filter oracle on passwordHash -> blocked
        assertThatThrownBy(() -> users.find(Filters.eq("passwordHash", "x"))
                .projection(new Document("name", 1)).limit(5).first())
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("passwordHash");

        // 5. distinct("passwordHash") -> blocked
        DistinctIterable<String> dist = users.distinct("passwordHash", String.class);
        assertThatThrownBy(dist::first)
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("passwordHash");

        // 6. Clean inclusion projection on non-sensitive fields -> allowed!
        users.find(Filters.eq("active", true)).projection(new Document("name", 1)).limit(5).first();
    }

    @Test
    void perfP0_1_disabledExplainAnalyzerDoesNotEncodeFilterOrSortSecondTime() {
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        try (MongoAsyncExplainAnalyzer disabledExplain = new MongoAsyncExplainAnalyzer(
                publisher, MongoExplainConfig.DISABLED, ExplainMetrics.NOOP, OptzCacheFactory.defaultFactory())) {
            assertThat(disabledExplain.isEnabled()).isFalse();

            MongoRuleEngine engine = createEngine(MongoConfig.defaults(), disabledExplain);
            MongoClient client = SmartMongoClientProxy.wrap(stubClient("app", "orders", new AtomicInteger()), engine);
            MongoCollection<Document> orders = client.getDatabase("app").getCollection("orders");

            AtomicInteger encodeCount = new AtomicInteger();
            Bson countingFilter = new Bson() {
                @Override
                public <TDocument> BsonDocument toBsonDocument(
                        Class<TDocument> documentClass, org.bson.codecs.configuration.CodecRegistry codecRegistry) {
                    encodeCount.incrementAndGet();
                    return new BsonDocument("status", new org.bson.BsonString("OPEN"));
                }
            };

            orders.find(countingFilter).first();
            // Encoded strictly ONCE (for BsonAnalyzer) and ZERO times for disabled MongoAsyncExplainAnalyzer!
            assertThat(encodeCount.get()).isEqualTo(1);
        }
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
    private static MongoClient stubClient(String dbName, String defaultCollName, AtomicInteger delegateCalls) {
        ClassLoader cl = MongoAuditP0HardeningTest.class.getClassLoader();
        MongoCursor<Document> cursor = (MongoCursor<Document>) Proxy.newProxyInstance(
                cl, new Class<?>[] {MongoCursor.class}, (p, m, a) -> defaultReturn(m));
        MongoIterable<Object> mappedIter = (MongoIterable<Object>) Proxy.newProxyInstance(
                cl, new Class<?>[] {MongoIterable.class}, (p, m, a) -> defaultReturn(m));
        FindIterable<Document> findIter = (FindIterable<Document>) Proxy.newProxyInstance(
                cl, new Class<?>[] {FindIterable.class}, (p, m, a) -> {
                    if ("map".equals(m.getName())) {
                        return mappedIter;
                    }
                    if ("iterator".equals(m.getName()) || "cursor".equals(m.getName())) {
                        delegateCalls.incrementAndGet();
                        return cursor;
                    }
                    return m.getReturnType().isAssignableFrom(FindIterable.class) ? p : defaultReturn(m);
                });
        AggregateIterable<Document> aggIter = (AggregateIterable<Document>) Proxy.newProxyInstance(
                cl, new Class<?>[] {AggregateIterable.class}, (p, m, a) -> {
                    if ("map".equals(m.getName())) {
                        return mappedIter;
                    }
                    return m.getReturnType().isAssignableFrom(AggregateIterable.class) ? p : defaultReturn(m);
                });
        DistinctIterable<Object> distIter = (DistinctIterable<Object>) Proxy.newProxyInstance(
                cl, new Class<?>[] {DistinctIterable.class}, (p, m, a) ->
                        m.getReturnType().isAssignableFrom(DistinctIterable.class) ? p : defaultReturn(m));

        java.util.function.Function<String, MongoCollection<Document>> collFactory = collName ->
                (MongoCollection<Document>) Proxy.newProxyInstance(
                        cl, new Class<?>[] {MongoCollection.class}, (p, m, a) -> switch (m.getName()) {
                            case "getNamespace" -> new MongoNamespace(dbName, collName);
                            case "getCodecRegistry" -> MongoClientSettings.getDefaultCodecRegistry();
                            case "find" -> findIter;
                            case "aggregate" -> aggIter;
                            case "distinct" -> distIter;
                            case "deleteMany", "deleteOne", "bulkWrite" -> {
                                delegateCalls.incrementAndGet();
                                yield null;
                            }
                            default -> m.getName().startsWith("with") ? p : defaultReturn(m);
                        });

        MongoDatabase db = (MongoDatabase) Proxy.newProxyInstance(
                cl, new Class<?>[] {MongoDatabase.class}, (p, m, a) -> switch (m.getName()) {
                    case "getName" -> dbName;
                    case "getCodecRegistry" -> MongoClientSettings.getDefaultCodecRegistry();
                    case "getCollection" -> collFactory.apply(
                            a != null && a.length > 0 && a[0] instanceof String s ? s : defaultCollName);
                    default -> m.getName().startsWith("with") ? p : defaultReturn(m);
                });

        MongoCluster cluster = (MongoCluster) Proxy.newProxyInstance(
                cl, new Class<?>[] {MongoCluster.class}, (p, m, a) -> switch (m.getName()) {
                    case "getDatabase" -> db;
                    case "getCodecRegistry" -> MongoClientSettings.getDefaultCodecRegistry();
                    default -> m.getName().startsWith("with") ? p : defaultReturn(m);
                });

        return (MongoClient) Proxy.newProxyInstance(
                cl, new Class<?>[] {MongoClient.class}, (p, m, a) -> switch (m.getName()) {
                    case "getDatabase" -> db;
                    case "getCodecRegistry" -> MongoClientSettings.getDefaultCodecRegistry();
                    default -> m.getName().startsWith("with") ? cluster : defaultReturn(m);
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
            return "StubMongoP0";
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
