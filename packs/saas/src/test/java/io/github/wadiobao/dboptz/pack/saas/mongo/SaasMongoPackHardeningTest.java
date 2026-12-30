package io.github.wadiobao.dboptz.pack.saas.mongo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.ExplainVerbosity;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoNamespace;
import com.mongodb.client.AggregateIterable;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.MongoIterable;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzTenantContext;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig.TenantConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoGuardViolationException;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationKind;
import io.github.wadiobao.dboptz.mongo.api.pack.MongoRulePack;
import io.github.wadiobao.dboptz.mongo.api.pack.MongoRulePackLoader;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleEngine;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleRegistry;
import io.github.wadiobao.dboptz.mongo.internal.BsonAnalyzer;
import io.github.wadiobao.dboptz.mongo.proxy.SmartMongoClientProxy;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.Document;
import org.junit.jupiter.api.Test;

/**
 * Security &amp; hardening test suite for {@link SaasMongoRulePack} (MongoDB multi-tenant isolation
 * and runtime Anti-IDOR enforcement, discovered via {@link MongoRulePackLoader}).
 */
class SaasMongoPackHardeningTest {

    @Test
    void serviceLoaderDiscoversSaasMongoRulePackAndRegistersTenantRules() {
        List<MongoRulePack> packs = MongoRulePackLoader.discover();
        assertThat(packs).extracting(MongoRulePack::id).contains(SaasMongoRulePack.PACK_ID);

        TenantConfig tenantCfg = new TenantConfig(
                true, "tenantId", List.of("orders"), List.of(),
                false, true, false, true, true, true);
        MongoRuleRegistry registry = MongoRuleRegistry.fromConfig(
                MongoConfig.defaults().withTenant(tenantCfg), false, List.of());
        assertThat(registry.mongoRules())
                .extracting(r -> r.id())
                .contains(MongoTenantIsolationRule.RULE_ID, MongoTenantInsertRequiredRule.RULE_ID);
    }

    @Test
    void enforcesTenantIsolationAntiIdorLookupAndInsertChecks() {
        TenantConfig tenantCfg = new TenantConfig(
                true, "tenantId", List.of("orders", "invoices"), List.of("public_*"),
                false, true, false, true, true, true);
        MongoConfig cfg = MongoConfig.defaults().withTenant(tenantCfg);
        MongoRuleEngine engine = createEngine(cfg);
        BsonAnalyzer analyzer = new BsonAnalyzer(cfg);

        // 1. Missing OptzTenantContext -> blocked fail-closed (requireTenantContext=true)
        assertThatThrownBy(() -> engine.evaluate(
                analyzer.analyzeFilterOp(MongoOperationKind.FIND, "app", "orders",
                        Filters.eq("tenantId", "t1"), null, 10, null, false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .satisfies(ex -> {
                    MongoGuardViolationException m = (MongoGuardViolationException) ex;
                    assertThat(m.getEngine()).isEqualTo("mongodb");
                    assertThat(m.getRuleId()).isEqualTo(MongoTenantIsolationRule.RULE_ID);
                });

        try (OptzTenantContext.Scope ignored = OptzTenantContext.open("t1")) {
            // 2. Matching tenant -> allowed
            engine.evaluate(analyzer.analyzeFilterOp(MongoOperationKind.FIND, "app", "orders",
                    Filters.eq("tenantId", "t1"), null, 10, null, false, null), null);

            // 3. IDOR wrong tenant -> blocked
            assertThatThrownBy(() -> engine.evaluate(
                    analyzer.analyzeFilterOp(MongoOperationKind.FIND, "app", "orders",
                            Filters.eq("tenantId", "t2"), null, 10, null, false, null), null))
                    .isInstanceOf(MongoGuardViolationException.class)
                    .hasMessageContaining("IDOR");

            // 4. estimatedDocumentCount() -> blocked
            assertThatThrownBy(() -> engine.evaluate(
                    analyzer.analyzeSimpleOp(MongoOperationKind.ESTIMATED_COUNT, "app", "orders"), null))
                    .isInstanceOf(MongoGuardViolationException.class)
                    .hasMessageContaining("estimatedDocumentCount");

            // 5. Cross-tenant unscoped $lookup into protected 'invoices' -> blocked
            assertThatThrownBy(() -> engine.evaluate(
                    analyzer.analyzeAggregateOp("app", "orders", List.of(
                            Aggregates.match(Filters.eq("tenantId", "t1")),
                            new Document("$lookup", new Document("from", "invoices")
                                    .append("localField", "invoiceId")
                                    .append("foreignField", "_id")
                                    .append("as", "inv"))), false, null), null))
                    .isInstanceOf(MongoGuardViolationException.class)
                    .hasMessageContaining("invoices");

            // 6. Scoped pipeline $lookup with leading tenant $match -> allowed
            engine.evaluate(analyzer.analyzeAggregateOp("app", "orders", List.of(
                    Aggregates.match(Filters.eq("tenantId", "t1")),
                    new Document("$lookup", new Document("from", "invoices")
                            .append("pipeline", List.of(Aggregates.match(Filters.eq("tenantId", "t1"))))
                            .append("as", "inv"))), false, null), null);

            // 7. Insert missing tenantId or mismatched tenantId -> blocked
            assertThatThrownBy(() -> engine.evaluate(
                    analyzer.analyzeInsertOp(MongoOperationKind.INSERT_ONE, "app", "orders",
                            List.of(new Document("amount", 50)), null), null))
                    .isInstanceOf(MongoGuardViolationException.class)
                    .satisfies(e -> assertThat(((MongoGuardViolationException) e).getRuleId())
                            .isEqualTo(MongoTenantInsertRequiredRule.RULE_ID));

            assertThatThrownBy(() -> engine.evaluate(
                    analyzer.analyzeInsertOp(MongoOperationKind.INSERT_MANY, "app", "orders",
                            List.of(new Document("tenantId", "t1"), new Document("tenantId", "t2")), null), null))
                    .isInstanceOf(MongoGuardViolationException.class)
                    .hasMessageContaining("IDOR");

            // 8. Matching insert -> allowed
            engine.evaluate(analyzer.analyzeInsertOp(MongoOperationKind.INSERT_ONE, "app", "orders",
                    List.of(new Document("tenantId", "t1").append("amount", 50)), null), null);
        }
    }

    @Test
    void blocksLazyMutationWatchDdlRunCommandAndPipelineTamperingOnProtectedCollections() {
        TenantConfig tenant = new TenantConfig(
                true, "tenantId", List.of("orders"), List.of(),
                false, true, false, true, true, true);
        MongoRuleEngine engine = createEngine(MongoConfig.defaults().withTenant(tenant));
        MongoClient client = SmartMongoClientProxy.wrap(stubClient("app", "orders", new AtomicInteger()), engine);
        MongoDatabase db = client.getDatabase("app");
        MongoCollection<Document> orders = db.getCollection("orders");

        try (OptzTenantContext.Scope ignored = OptzTenantContext.open("t1")) {
            // Post-eval mutation, filter(null) desync, and map() escape
            FindIterable<Document> mutable = orders.find(Filters.eq("tenantId", "t1"));
            mutable.first();
            mutable.filter(new Document());
            assertThatThrownBy(() -> mutable.into(new ArrayList<>()))
                    .isInstanceOf(MongoGuardViolationException.class);

            FindIterable<Document> nullReset = orders.find(Filters.eq("tenantId", "t1")).filter(null);
            assertThatThrownBy(nullReset::first).isInstanceOf(MongoGuardViolationException.class);

            FindIterable<Document> forMap = orders.find(Filters.eq("tenantId", "t1"));
            MongoIterable<String> mapped = forMap.map(Document::toJson);
            forMap.filter(null);
            assertThatThrownBy(mapped::first).isInstanceOf(MongoGuardViolationException.class);

            // Watch, renameCollection, createView, runCommand({explain}) blind oracle
            assertThatThrownBy(client::watch).isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(db::watch).isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(orders::watch).isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(() -> orders.renameCollection(new MongoNamespace("app", "public_orders")))
                    .isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(() -> db.createView("public_view", "orders", List.of()))
                    .isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(() -> orders.aggregate(List.of(Aggregates.match(Filters.eq("tenantId", "t2"))))
                    .explain(ExplainVerbosity.EXECUTION_STATS))
                    .isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(() -> db.runCommand(new Document("explain",
                    new Document("find", "orders").append("filter", new Document("secret", "x")))))
                    .isInstanceOf(MongoGuardViolationException.class);

            // Multi-entry runCommand({delete}) item #2 unscoped
            Document multiDelete = new Document("delete", "orders")
                    .append("deletes", List.of(
                            new Document("q", new Document("tenantId", "t1")).append("limit", 0),
                            new Document("q", new Document("status", "ACTIVE")).append("limit", 0)));
            assertThatThrownBy(() -> db.runCommand(multiDelete))
                    .isInstanceOf(MongoGuardViolationException.class);

            // runCommand({update}) replacement doc & findAndModify pipeline array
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

            // updateOne pipeline $project stripping or hijacking tenantId
            assertThatThrownBy(() -> orders.updateOne(
                    Filters.eq("tenantId", "t1"),
                    List.of(new Document("$project", new Document("tenantId", 0)))))
                    .isInstanceOf(MongoGuardViolationException.class);
            assertThatThrownBy(() -> orders.updateOne(
                    Filters.eq("tenantId", "t1"),
                    List.of(new Document("$project", new Document("tenantId", new Document("$literal", "t2"))))))
                    .isInstanceOf(MongoGuardViolationException.class);

            // $out & $merge targeting protected 'orders'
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
    void blocksNestedTenantParentOverwriteUpsertInDropDbAndRunCommandAdminMutations() {
        TenantConfig nestedTenant = new TenantConfig(
                true, "meta.tenantId", List.of("orders"), List.of(),
                false, true, true, true, true, true);
        MongoConfig cfg = MongoConfig.defaults().withTenant(nestedTenant);
        MongoRuleEngine engine = createEngine(cfg);
        BsonAnalyzer analyzer = new BsonAnalyzer(cfg);

        try (OptzTenantContext.Scope ignored = OptzTenantContext.open("t1")) {
            // Nested tenantField "meta.tenantId" parent overwrite "$set: {meta: ...}" blocked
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

            // upsert=true with $in filter without $setOnInsert -> blocked
            assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeUpdateOp(
                    MongoOperationKind.UPDATE_ONE, "app", "orders",
                    Filters.in("meta.tenantId", "t1", "t1"),
                    new Document("$set", new Document("status", "NEW")),
                    null, null, true, false, null), null))
                    .isInstanceOf(MongoGuardViolationException.class)
                    .hasMessageContaining("Upsert");

            // DROP_DATABASE, runCommand({renameCollection:"app.orders"}), runCommand({bulkWrite:1}) -> blocked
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
    }

    private static MongoRuleEngine createEngine(MongoConfig cfg) {
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        MongoRuleRegistry registry = MongoRuleRegistry.fromConfig(cfg, false, List.of());
        return new MongoRuleEngine(
                cfg, registry, new ModeResolver(Mode.ENFORCE, Map.of()), new RuntimeControl(true, false),
                publisher, EvaluationMetrics.NOOP, null, null);
    }

    @SuppressWarnings("unchecked")
    private static MongoClient stubClient(String dbName, String defaultCollName, AtomicInteger delegateCalls) {
        ClassLoader cl = SaasMongoPackHardeningTest.class.getClassLoader();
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

        java.util.function.Function<String, MongoCollection<Document>> collFactory = collName ->
                (MongoCollection<Document>) Proxy.newProxyInstance(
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
                    case "getCollection" -> collFactory.apply(
                            a != null && a.length > 0 && a[0] instanceof String s ? s : defaultCollName);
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
            return "StubSaasMongo";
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
