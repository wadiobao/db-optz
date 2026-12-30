package io.github.wadiobao.dboptz.mongo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoNamespace;
import com.mongodb.ReadPreference;
import com.mongodb.client.AggregateIterable;
import com.mongodb.client.ClientSession;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.DeleteManyModel;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.InsertOneModel;
import io.github.wadiobao.dboptz.kernel.api.EvaluationMetrics;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.engine.FindingPublisher;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoGuardViolationException;
import io.github.wadiobao.dboptz.mongo.engine.MongoOperationTracker;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleEngine;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleRegistry;
import io.github.wadiobao.dboptz.mongo.proxy.SmartMongoClientProxy;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.Document;
import org.junit.jupiter.api.Test;

/** Pure-JDK proxy tests (no Mockito/ByteBuddy) verifying lazy iterables, idempotency, bulkWrite, ClientSession, with*, and N+1. */
class SmartMongoProxyTest {

    @Test
    void wrappingIsStrictlyIdempotentAndPreservesProxyAcrossWithMutators() {
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        MongoRuleEngine engine = createEngine(MongoConfig.defaults(), Mode.ENFORCE, recorder);
        AtomicInteger deleteCalls = new AtomicInteger();

        MongoClient rawClient = stubClient("app", "orders", deleteCalls);
        MongoClient wrapped1 = SmartMongoClientProxy.wrap(rawClient, engine);
        MongoClient wrapped2 = SmartMongoClientProxy.wrap(wrapped1, engine);
        assertThat(wrapped2).isSameAs(wrapped1);
        assertThat(SmartMongoClientProxy.isWrapped(wrapped1)).isTrue();

        MongoDatabase db = wrapped1.getDatabase("app").withReadPreference(ReadPreference.secondaryPreferred());
        assertThat(SmartMongoClientProxy.isWrapped(db)).isTrue();

        MongoCollection<Document> coll = db.getCollection("orders").withReadPreference(ReadPreference.primary());
        assertThat(SmartMongoClientProxy.isWrapped(coll)).isTrue();

        // Empty filter deleteMany MUST be blocked BEFORE hitting delegate
        assertThatThrownBy(() -> coll.deleteMany(new Document()))
                .isInstanceOf(MongoGuardViolationException.class)
                .satisfies(e -> assertThat(((MongoGuardViolationException) e).getRuleId())
                        .isEqualTo("MONGO_GUARD_EMPTY_FILTER_WRITE"));
        assertThat(deleteCalls.get()).isZero();
    }

    @Test
    void lazyFindAndAggregateEvaluateAtTerminalCallAndInspectBulkWriteAndClientSession() {
        MongoConfig cfg = MongoConfig.defaults().withReadOnly(true);
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        MongoRuleEngine engine = createEngine(cfg, Mode.ENFORCE, recorder);
        AtomicInteger execCalls = new AtomicInteger();

        MongoClient client = SmartMongoClientProxy.wrap(stubClient("app", "orders", execCalls), engine);
        MongoCollection<Document> orders = client.getDatabase("app").getCollection("orders");
        ClientSession stubSession = (ClientSession) Proxy.newProxyInstance(
                ClientSession.class.getClassLoader(),
                new Class<?>[] {ClientSession.class},
                (p, m, a) -> defaultReturn(m));

        // Lazy FindIterable captures .projection(...), .skip(...) and .limit(5) chained AFTER find(filter)
        FindIterable<Document> okFind = orders.find(Filters.eq("sku", "BOOK-1"))
                .projection(new Document("sku", 1))
                .skip(5000)
                .limit(5);
        okFind.first();
        assertThat(recorder.findings()).anyMatch(f -> "MONGO_LINT_LARGE_SKIP".equals(f.ruleId()));

        // Lazy FindIterable with $where -> blocked on terminal .first()!
        FindIterable<Document> jsFind = orders.find(new Document("$where", "true")).limit(5);
        assertThatThrownBy(jsFind::first)
                .isInstanceOf(MongoGuardViolationException.class)
                .satisfies(e -> assertThat(((MongoGuardViolationException) e).getRuleId())
                        .isEqualTo("MONGO_GUARD_NO_SERVER_JS"));

        // AggregateIterable.toCollection() with $out under read-only -> blocked!
        AggregateIterable<Document> writeAgg = orders.aggregate(
                List.of(Aggregates.match(Filters.eq("sku", "BOOK-1")), Aggregates.out("leaked")));
        assertThatThrownBy(writeAgg::toCollection)
                .isInstanceOf(MongoGuardViolationException.class)
                .satisfies(e -> assertThat(((MongoGuardViolationException) e).getRuleId())
                        .isEqualTo("MONGO_GUARD_READ_ONLY"));

        // ClientSession overload deleteMany({}) -> blocked!
        assertThatThrownBy(() -> orders.deleteMany(stubSession, new Document()))
                .isInstanceOf(MongoGuardViolationException.class);

        // bulkWrite inspects EVERY model (row #1 valid insert, row #2 empty deleteMany -> blocked!)
        MongoRuleEngine rwEngine = createEngine(MongoConfig.defaults(), Mode.ENFORCE, recorder);
        MongoCollection<Document> rwOrders = SmartMongoClientProxy.wrap(stubClient("app", "orders", execCalls), rwEngine)
                .getDatabase("app").getCollection("orders");
        assertThatThrownBy(() -> rwOrders.bulkWrite(List.of(
                new InsertOneModel<>(new Document("sku", "BOOK-1")),
                new DeleteManyModel<>(new Document()))))
                .isInstanceOf(MongoGuardViolationException.class)
                .satisfies(e -> assertThat(((MongoGuardViolationException) e).getRuleId())
                        .isEqualTo("MONGO_GUARD_EMPTY_FILTER_WRITE"));
    }

    @Test
    void operationTrackerDetectsMongoNPlusOneInsideOpenScope() {
        MongoConfig cfg = new MongoConfig(
                32, 2048, false, 1000, 3,
                MongoConfig.TenantConfig.DISABLED,
                MongoConfig.AiSandboxConfig.DISABLED,
                MongoConfig.defaults().explain());
        OptzFindingRecorder recorder = new OptzFindingRecorder();
        MongoRuleEngine engine = createEngine(cfg, Mode.OBSERVE, recorder);
        MongoClient client = SmartMongoClientProxy.wrap(stubClient("app", "orders", new AtomicInteger()), engine);
        MongoCollection<Document> orders = client.getDatabase("app").getCollection("orders");

        try (MongoOperationTracker.Scope ignored = MongoOperationTracker.openScope()) {
            for (int i = 0; i < 4; i++) {
                orders.find(Filters.eq("orderId", i)).first();
            }
        }

        assertThat(recorder.findings())
                .anyMatch(f -> MongoOperationTracker.RULE_ID.equals(f.ruleId()) && "mongodb".equals(f.engine()));
        // Verify @AssertDbOptzClean's recorder.assertClean(...) automatically fails on MONGO_LINT_N_PLUS_ONE
        assertThatThrownBy(() -> recorder.assertClean(Severity.ERROR, java.util.Set.of(), java.util.Set.of(), false))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("MONGO_LINT_N_PLUS_ONE");
    }

    private static MongoRuleEngine createEngine(MongoConfig cfg, Mode mode, OptzFindingRecorder recorder) {
        ModeResolver resolver = new ModeResolver(mode, Map.of());
        RuntimeControl rc = new RuntimeControl(true, false);
        FindingPublisher publisher = new FindingPublisher(Severity.INFO, Duration.ZERO, List.of(recorder));
        MongoOperationTracker tracker = new MongoOperationTracker(cfg.nPlusOneThreshold(), resolver, rc, publisher);
        MongoRuleRegistry registry = MongoRuleRegistry.fromConfig(cfg, false, List.of());
        return new MongoRuleEngine(cfg, registry, resolver, rc, publisher, EvaluationMetrics.NOOP, tracker, null);
    }

    @SuppressWarnings("unchecked")
    private static MongoClient stubClient(String dbName, String collName, AtomicInteger delegateCalls) {
        ClassLoader cl = SmartMongoProxyTest.class.getClassLoader();
        MongoCursor<Document> cursor = (MongoCursor<Document>) Proxy.newProxyInstance(
                cl, new Class<?>[] {MongoCursor.class}, (p, m, a) -> defaultReturn(m));
        FindIterable<Document> findIter = (FindIterable<Document>) Proxy.newProxyInstance(
                cl, new Class<?>[] {FindIterable.class}, (p, m, a) -> {
                    if ("iterator".equals(m.getName()) || "cursor".equals(m.getName())) {
                        delegateCalls.incrementAndGet();
                        return cursor;
                    }
                    if ("first".equals(m.getName())) {
                        delegateCalls.incrementAndGet();
                        return null;
                    }
                    return m.getReturnType().isAssignableFrom(FindIterable.class) ? p : defaultReturn(m);
                });
        AggregateIterable<Document> aggIter = (AggregateIterable<Document>) Proxy.newProxyInstance(
                cl, new Class<?>[] {AggregateIterable.class}, (p, m, a) -> {
                    if ("iterator".equals(m.getName()) || "cursor".equals(m.getName())) {
                        delegateCalls.incrementAndGet();
                        return cursor;
                    }
                    return m.getReturnType().isAssignableFrom(AggregateIterable.class) ? p : defaultReturn(m);
                });
        MongoCollection<Document> coll = (MongoCollection<Document>) Proxy.newProxyInstance(
                cl, new Class<?>[] {MongoCollection.class}, (p, m, a) -> switch (m.getName()) {
                    case "getNamespace" -> new MongoNamespace(dbName, collName);
                    case "getCodecRegistry" -> MongoClientSettings.getDefaultCodecRegistry();
                    case "find" -> findIter;
                    case "aggregate" -> aggIter;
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
                    case "getCollection" -> coll;
                    default -> m.getName().startsWith("with") ? p : defaultReturn(m);
                });
        return (MongoClient) Proxy.newProxyInstance(
                cl, new Class<?>[] {MongoClient.class}, (p, m, a) ->
                        "getDatabase".equals(m.getName()) ? db : defaultReturn(m));
    }

    private static Object defaultReturn(Method m) {
        if ("hashCode".equals(m.getName())) {
            return System.identityHashCode(m);
        }
        if ("equals".equals(m.getName())) {
            return Boolean.FALSE;
        }
        if ("toString".equals(m.getName())) {
            return "StubMongoDriver";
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
