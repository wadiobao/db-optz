package io.github.wadiobao.dboptz.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.MongoClientSettings;
import com.mongodb.MongoNamespace;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzTenantContext;
import io.github.wadiobao.dboptz.kernel.testing.OptzFindingRecorder;
import io.github.wadiobao.dboptz.mongo.api.MongoGuardViolationException;
import io.github.wadiobao.dboptz.mongo.engine.MongoOperationTracker;
import io.github.wadiobao.dboptz.mongo.proxy.SmartMongoClientProxy;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.data.mongodb.MongoDatabaseFactory;

class DbOptzMongoAutoConfigurationTest {

    @Test
    void polyglotContextValidatesMongoRulesWrapsClientAndFactoryWithoutDoubleEvaluationAndSharesActuator() {
        Map<String, Object> props = Map.ofEntries(
                Map.entry("db-optz.metadata.enabled", "false"),
                Map.entry("db-optz.actuator.allow-write", "true"),
                Map.entry("db-optz.testing.record-findings", "true"),
                Map.entry("db-optz.rules.MONGO_GUARD_EMPTY_FILTER_WRITE", "ENFORCE"),
                Map.entry("db-optz.rules.MONGO_GUARD_TENANT_ISOLATION", "ENFORCE"),
                Map.entry("db-optz.rules.MONGO_GUARD_TENANT_INSERT_REQUIRED", "ENFORCE"),
                Map.entry("db-optz.mongo.n-plus-one-threshold", "3"),
                Map.entry("db-optz.mongo.tenant.enabled", "true"),
                Map.entry("db-optz.mongo.tenant.tenant-field", "tenantId"),
                Map.entry("db-optz.mongo.tenant.tenant-collections[0]", "orders"),
                Map.entry("db-optz.mongo.tenant.require-tenant-context", "true"));

        try (AnnotationConfigApplicationContext ctx = createContext(
                props,
                new Class<?>[] {
                        DbOptzKernelAutoConfiguration.class,
                        DbOptzSqlAutoConfiguration.class,
                        DbOptzMongoAutoConfiguration.class,
                        StubMongoBeansConfig.class
                })) {

            // 1. Both MongoClient and MongoDatabaseFactory are wrapped idempotently
            MongoClient client = ctx.getBean(MongoClient.class);
            assertThat(SmartMongoClientProxy.isWrapped(client)).isTrue();
            MongoDatabaseFactory factory = ctx.getBean(MongoDatabaseFactory.class);
            MongoDatabase dbFromFactory = factory.getMongoDatabase();
            assertThat(SmartMongoClientProxy.isWrapped(dbFromFactory)).isTrue();

            // 2. Single /actuator/dboptz lists BOTH SQL and MongoDB rules + supports live override on MONGO_*
            DbOptzActuatorEndpoint actuator = ctx.getBean(DbOptzActuatorEndpoint.class);
            Map<String, Object> status = actuator.status();
            assertThat(status).containsKey("parserCache");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rules = (List<Map<String, Object>>) status.get("rules");
            assertThat(rules).extracting(r -> r.get("engine") + ":" + r.get("id"))
                    .contains("sql:GUARD_WRITE_WITHOUT_WHERE", "mongodb:MONGO_GUARD_EMPTY_FILTER_WRITE");

            // 3. Runtime Anti-IDOR enforcement via MongoDatabaseFactory -> MongoCollection
            MongoCollection<Document> orders = dbFromFactory.getCollection("orders");
            try (OptzTenantContext.Scope ignored = OptzTenantContext.open("tenant-1")) {
                orders.find(Filters.eq("tenantId", "tenant-1")).first();

                assertThatThrownBy(() -> orders.find(Filters.eq("tenantId", "tenant-2")).first())
                        .isInstanceOf(MongoGuardViolationException.class)
                        .hasMessageContaining("IDOR");

                assertThatThrownBy(() -> orders.deleteMany(new Document()))
                        .isInstanceOf(MongoGuardViolationException.class);
            }

            // 4. Verify NO double-evaluation: 2 identical calls do NOT trigger threshold=3; 3rd call DOES
            OptzFindingRecorder recorder = ctx.getBean(OptzFindingRecorder.class);
            recorder.clear();
            try (OptzTenantContext.Scope ignored = OptzTenantContext.open("tenant-1");
                    MongoOperationTracker.Scope n1 = MongoOperationTracker.openScope()) {
                orders.find(Filters.and(Filters.eq("tenantId", "tenant-1"), Filters.eq("k", 1))).first();
                orders.find(Filters.and(Filters.eq("tenantId", "tenant-1"), Filters.eq("k", 2))).first();
                assertThat(recorder.findings())
                        .noneMatch(f -> MongoOperationTracker.RULE_ID.equals(f.ruleId()));

                orders.find(Filters.and(Filters.eq("tenantId", "tenant-1"), Filters.eq("k", 3))).first();
                assertThat(recorder.findings())
                        .anyMatch(f -> MongoOperationTracker.RULE_ID.equals(f.ruleId()));
            }

            // 5. Live Actuator override turns MONGO_GUARD_EMPTY_FILTER_WRITE to OFF without restart
            actuator.update(null, null, "MONGO_GUARD_EMPTY_FILTER_WRITE", Mode.OFF, null);
            try (OptzTenantContext.Scope ignored = OptzTenantContext.open("tenant-1")) {
                // Still guarded by tenant isolation, so pass valid tenant filter
                orders.deleteMany(Filters.eq("tenantId", "tenant-1"));
            }
        }
    }

    @Test
    void mongoOnlyContextStartsWithoutSqlAutoConfigurationAndExposesActuatorWithoutParserCache() {
        Map<String, Object> props = Map.of(
                "db-optz.rules.MONGO_GUARD_READ_ONLY", "ENFORCE",
                "db-optz.mongo.enabled", "true");

        try (AnnotationConfigApplicationContext ctx = createContext(
                props,
                new Class<?>[] {
                        DbOptzKernelAutoConfiguration.class,
                        DbOptzMongoAutoConfiguration.class,
                        StubMongoBeansConfig.class
                })) {

            DbOptzActuatorEndpoint actuator = ctx.getBean(DbOptzActuatorEndpoint.class);
            Map<String, Object> status = actuator.status();
            assertThat(status).doesNotContainKey("parserCache");

            MongoClient client = ctx.getBean(MongoClient.class);
            MongoCollection<Document> coll = client.getDatabase("app").getCollection("items");
            assertThatThrownBy(() -> coll.insertOne(new Document("name", "x")))
                    .isInstanceOf(MongoGuardViolationException.class)
                    .satisfies(e -> assertThat(((MongoGuardViolationException) e).getRuleId())
                            .isEqualTo("MONGO_GUARD_READ_ONLY"));
        }
    }

    @Test
    void masterDisableSwitchPreventsMongoAutoConfigurationCrashAndEnforceOnDisabledGuardFailsFast() {
        // SEC-P1-7 (1): db-optz.enabled=false must cleanly skip DbOptzMongoAutoConfiguration without NoSuchBeanDefinitionException
        try (AnnotationConfigApplicationContext ctx = createContext(
                Map.of("db-optz.enabled", "false"),
                new Class<?>[] {
                        DbOptzKernelAutoConfiguration.class,
                        DbOptzMongoAutoConfiguration.class,
                        StubMongoBeansConfig.class
                })) {
            MongoClient client = ctx.getBean(MongoClient.class);
            assertThat(SmartMongoClientProxy.isWrapped(client)).isFalse();
        }

        // SEC-P1-7 (2): db-optz.rules.MONGO_GUARD_TENANT_ISOLATION=ENFORCE without tenant.enabled=true must fail fast
        assertThatThrownBy(() -> createContext(
                Map.of("db-optz.rules.MONGO_GUARD_TENANT_ISOLATION", "ENFORCE"),
                new Class<?>[] {
                        DbOptzKernelAutoConfiguration.class,
                        DbOptzMongoAutoConfiguration.class,
                        StubMongoBeansConfig.class
                }))
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .hasStackTraceContaining("db-optz.mongo.tenant.enabled=true");
    }

    private static AnnotationConfigApplicationContext createContext(
            Map<String, Object> properties, Class<?>[] configs) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", properties));
        ctx.register(configs);
        ctx.refresh();
        return ctx;
    }

    @Configuration
    static class StubMongoBeansConfig {

        @Bean
        MongoClient mongoClient() {
            return stubClient();
        }

        @Bean
        MongoDatabaseFactory mongoDatabaseFactory(MongoClient mongoClient) {
            return (MongoDatabaseFactory) Proxy.newProxyInstance(
                    MongoDatabaseFactory.class.getClassLoader(),
                    new Class<?>[] {MongoDatabaseFactory.class},
                    (p, m, a) -> {
                        if ("getMongoDatabase".equals(m.getName())) {
                            String name = (a != null && a.length == 1 && a[0] instanceof String s) ? s : "app";
                            return mongoClient.getDatabase(name);
                        }
                        return defaultReturn(m);
                    });
        }
    }

    @SuppressWarnings("unchecked")
    private static MongoClient stubClient() {
        ClassLoader cl = DbOptzMongoAutoConfigurationTest.class.getClassLoader();
        MongoCursor<Document> cursor = (MongoCursor<Document>) Proxy.newProxyInstance(
                cl, new Class<?>[] {MongoCursor.class}, (p, m, a) -> defaultReturn(m));
        FindIterable<Document> findIter = (FindIterable<Document>) Proxy.newProxyInstance(
                cl, new Class<?>[] {FindIterable.class}, (p, m, a) -> {
                    if ("iterator".equals(m.getName()) || "cursor".equals(m.getName())) {
                        return cursor;
                    }
                    return m.getReturnType().isAssignableFrom(FindIterable.class) ? p : defaultReturn(m);
                });
        MongoCollection<Document> coll = (MongoCollection<Document>) Proxy.newProxyInstance(
                cl, new Class<?>[] {MongoCollection.class}, (p, m, a) -> switch (m.getName()) {
                    case "getNamespace" -> new MongoNamespace("app", "orders");
                    case "getCodecRegistry" -> MongoClientSettings.getDefaultCodecRegistry();
                    case "find" -> findIter;
                    default -> m.getName().startsWith("with") ? p : defaultReturn(m);
                });
        MongoDatabase db = (MongoDatabase) Proxy.newProxyInstance(
                cl, new Class<?>[] {MongoDatabase.class}, (p, m, a) -> switch (m.getName()) {
                    case "getName" -> "app";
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
            return "StubMongoSpringBean";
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
