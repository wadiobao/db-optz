package io.github.wadiobao.dboptz.pack.aisandbox.mongo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.ExplainVerbosity;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoNamespace;
import com.mongodb.client.AggregateIterable;
import com.mongodb.client.DistinctIterable;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig.AiSandboxConfig;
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
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.Test;

/**
 * Security &amp; hardening test suite for {@link AiSandboxMongoRulePack} (MongoDB AI / Text-to-MQL
 * fail-closed sandbox, discovered via {@link MongoRulePackLoader}).
 */
class AiSandboxMongoPackHardeningTest {

    @Test
    void serviceLoaderDiscoversAiSandboxMongoRulePackAndRegistersGuard() {
        List<MongoRulePack> packs = MongoRulePackLoader.discover();
        assertThat(packs).extracting(MongoRulePack::id).contains(AiSandboxMongoRulePack.PACK_ID);

        AiSandboxConfig aiCfg = new AiSandboxConfig(
                true, List.of("products"), List.of(), List.of("passwordHash"), 50, 200, 4, 1);
        MongoRuleRegistry registry = MongoRuleRegistry.fromConfig(
                MongoConfig.defaults().withAiSandbox(aiCfg), false, List.of());
        assertThat(registry.mongoRules())
                .extracting(r -> r.id())
                .contains(MongoAiSandboxRule.RULE_ID);
    }

    @Test
    void enforcesBoundsCollectionsDeniedFieldsReadOnlyAndAllowsPing() {
        AiSandboxConfig aiCfg = new AiSandboxConfig(
                true, List.of("products", "orders"), List.of("audit_*"),
                List.of("passwordHash", "*_secret"), 50, 200, 4, 1);
        MongoConfig cfg = MongoConfig.defaults().withAiSandbox(aiCfg).withReadOnly(true);
        MongoRuleEngine engine = createEngine(cfg);
        BsonAnalyzer analyzer = new BsonAnalyzer(cfg);

        // Allowed bounded read on allowlisted collection
        engine.evaluate(analyzer.analyzeFilterOp(MongoOperationKind.FIND, "app", "products",
                Filters.eq("category", "books"), new Document("name", 1), 20, 0, false, null), null);

        // Missing limit -> blocked
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "products", Filters.eq("category", "books"),
                null, null, null, false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("limit");

        // Non-allowlisted collection -> blocked
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "users", Filters.eq("id", 1),
                null, 10, null, false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("non-allowlisted");

        // Denied field projection -> blocked
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeFilterOp(
                MongoOperationKind.FIND, "app", "products", Filters.eq("id", 1),
                new Document("api_secret", 1), 10, null, false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("api_secret");

        // $documents fabrication -> blocked
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeAggregateOp(
                "app", "products", List.of(new Document("$documents", List.of(new Document("x", 1))), Aggregates.limit(5)),
                false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("$documents");

        // Write blocked by MONGO_GUARD_READ_ONLY
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeInsertOp(
                MongoOperationKind.INSERT_ONE, "app", "products", List.of(new Document("name", "a")), null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .satisfies(e -> assertThat(((MongoGuardViolationException) e).getRuleId())
                        .isEqualTo("MONGO_GUARD_READ_ONLY"));

        // Infrastructure ping command allowed; metadata reconnaissance blocked
        engine.evaluate(analyzer.analyzeRunCommand("app", new Document("ping", 1), null), null);
        assertThatThrownBy(() -> engine.evaluate(
                analyzer.analyzeRunCommand("app", new Document("listCollections", 1), null), null))
                .isInstanceOf(MongoGuardViolationException.class);
        assertThatThrownBy(() -> engine.evaluate(
                analyzer.analyzeRunCommand("app", new Document("serverStatus", 1), null), null))
                .isInstanceOf(MongoGuardViolationException.class);
    }

    @Test
    void blocksNoProjectionExclusionAliasFilterOracleDistinctExplainAndMaxRowsViaProxy() {
        AiSandboxConfig ai = new AiSandboxConfig(
                true, List.of("users"), List.of(), List.of("passwordHash", "*_secret"), 20, 100, 5, 1);
        MongoRuleEngine engine = createEngine(MongoConfig.defaults().withAiSandbox(ai));
        MongoClient client = SmartMongoClientProxy.wrap(stubClient("app", "users"), engine);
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

        // 6. Lazy FindIterable with limit(999) > maxRows(20) -> blocked on terminal .first()
        FindIterable<Document> badFind = users.find(Filters.eq("active", true))
                .projection(new Document("name", 1)).limit(999);
        assertThatThrownBy(badFind::first)
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("maxRows");

        // 7. FindIterable.explain() & AggregateIterable.explain(EXECUTION_STATS) -> blocked in AI Sandbox
        assertThatThrownBy(() -> users.find(Filters.eq("active", true))
                .projection(new Document("name", 1)).limit(5).explain())
                .isInstanceOf(MongoGuardViolationException.class);
        assertThatThrownBy(() -> users.aggregate(List.of(Aggregates.match(Filters.eq("active", true)), Aggregates.limit(5)))
                .explain(ExplainVerbosity.EXECUTION_STATS))
                .isInstanceOf(MongoGuardViolationException.class);

        // 8. Clean inclusion projection on non-sensitive fields -> allowed!
        users.find(Filters.eq("active", true)).projection(new Document("name", 1)).limit(5).first();
    }

    @Test
    void blocks64BitLimitTruncationEarlyLimitAmplificationFacetOverflowAndCollectionlessAgg() {
        AiSandboxConfig ai = new AiSandboxConfig(
                true, List.of("orders"), List.of(), List.of(), 100, 500, 3, 2);
        MongoConfig cfg = MongoConfig.defaults().withAiSandbox(ai);
        MongoRuleEngine engine = createEngine(cfg);
        BsonAnalyzer analyzer = new BsonAnalyzer(cfg);

        // 1. 64-bit $limit: 4294967297L must NOT truncate to 1
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeAggregateOp(
                "app", "orders", List.of(new Document("$limit", 4294967297L)), false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("maxRows");

        // 2. Early $limit followed by $unwind invalidates limit -> blocked
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeAggregateOp(
                "app", "orders", List.of(Aggregates.limit(1), new Document("$unwind", "$items")), false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("limit");

        // 3. $facet hiding 4 inner stages exceeds maxPipelineStages=3 -> blocked
        assertThatThrownBy(() -> engine.evaluate(analyzer.analyzeAggregateOp(
                "app", "orders", List.of(
                        new Document("$facet", new Document("a", List.of(
                                Aggregates.limit(5), Aggregates.limit(5), Aggregates.limit(5), Aggregates.limit(5)))),
                        Aggregates.limit(5)), false, null), null))
                .isInstanceOf(MongoGuardViolationException.class)
                .hasMessageContaining("stages");

        // 4. Collection-less db.aggregate with $listCatalog -> blocked
        MongoConfig openAi = MongoConfig.defaults().withAiSandbox(
                new AiSandboxConfig(true, List.of(), List.of(), List.of(), 100, 500, 5, 2));
        MongoRuleEngine openEngine = createEngine(openAi);
        BsonAnalyzer openAnalyzer = new BsonAnalyzer(openAi);
        assertThatThrownBy(() -> openEngine.evaluate(openAnalyzer.analyzeAggregateOp(
                "app", "", List.of(new Document("$listCatalog", new Document()), Aggregates.limit(5)), false, null), null))
                .isInstanceOf(MongoGuardViolationException.class);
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
    private static MongoClient stubClient(String dbName, String collName) {
        ClassLoader cl = AiSandboxMongoPackHardeningTest.class.getClassLoader();
        FindIterable<Document> findIter = (FindIterable<Document>) Proxy.newProxyInstance(
                cl, new Class<?>[] {FindIterable.class}, (p, m, a) ->
                        m.getReturnType().isAssignableFrom(FindIterable.class) ? p : defaultReturn(m));
        AggregateIterable<Document> aggIter = (AggregateIterable<Document>) Proxy.newProxyInstance(
                cl, new Class<?>[] {AggregateIterable.class}, (p, m, a) ->
                        m.getReturnType().isAssignableFrom(AggregateIterable.class) ? p : defaultReturn(m));
        DistinctIterable<Object> distIter = (DistinctIterable<Object>) Proxy.newProxyInstance(
                cl, new Class<?>[] {DistinctIterable.class}, (p, m, a) ->
                        m.getReturnType().isAssignableFrom(DistinctIterable.class) ? p : defaultReturn(m));
        MongoCollection<Document> coll = (MongoCollection<Document>) Proxy.newProxyInstance(
                cl, new Class<?>[] {MongoCollection.class}, (p, m, a) -> switch (m.getName()) {
                    case "getNamespace" -> new MongoNamespace(dbName, collName);
                    case "getCodecRegistry" -> MongoClientSettings.getDefaultCodecRegistry();
                    case "find" -> findIter;
                    case "aggregate" -> aggIter;
                    case "distinct" -> distIter;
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
            return "StubAiSandboxMongo";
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
