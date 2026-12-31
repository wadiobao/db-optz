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
import io.github.wadiobao.dboptz.jdbc.proxy.SmartDataSourceProxy;
import io.github.wadiobao.dboptz.kernel.api.OptzRuleContributor;
import io.github.wadiobao.dboptz.kernel.api.OptzTenantContext;
import io.github.wadiobao.dboptz.mongo.api.MongoGuardViolationException;
import io.github.wadiobao.dboptz.mongo.proxy.SmartMongoClientProxy;
import io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;

/**
 * Verifies the Two-Axis Plugin Architecture isolation contract:
 * <ul>
 *   <li>Core starter classes ({@link DbOptzProperties}, {@link DbOptzKernelAutoConfiguration},
 *       {@link DbOptzActuatorEndpoint}) have zero bytecode/signature coupling to SQL, JDBC, MongoDB,
 *       or Domain Packs.</li>
 *   <li>MongoDB-only services boot cleanly with all SQL/JDBC/JSqlParser classes hidden from the
 *       classloader — including with {@code db-optz-pack-saas} and {@code db-optz-pack-ai-sandbox}
 *       enabled.</li>
 *   <li>PostgreSQL/SQL-only services boot cleanly with all MongoDB classes hidden.</li>
 *   <li>Enabling {@code db-optz.mongo.tenant.enabled=true} or {@code ai-sandbox.enabled=true}
 *       without the matching {@code MongoRulePack} plugin on the classpath fails fast at startup.</li>
 * </ul>
 */
class StarterPluginBoundaryTest {

    private static final List<String> FORBIDDEN_CORE_PREFIXES = List.of(
            "io.github.wadiobao.dboptz.sql.",
            "io.github.wadiobao.dboptz.jdbc.",
            "io.github.wadiobao.dboptz.dialect.",
            "io.github.wadiobao.dboptz.mongo.",
            "io.github.wadiobao.dboptz.pack.",
            "net.sf.jsqlparser.",
            "com.mongodb.",
            "org.bson.");

    @Test
    void pureKernelStarterClassesHaveZeroSqlJdbcMongoOrPackSignatures() {
        assertClassTreeFreeOfForbiddenTypes(DbOptzProperties.class);
        assertClassTreeFreeOfForbiddenTypes(DbOptzKernelAutoConfiguration.class);
        assertClassTreeFreeOfForbiddenTypes(DbOptzActuatorEndpoint.class);
    }

    @Test
    void mongoOnlyContextBootsCleanlyWithAllSqlAndJsqlParserClassesHidden() {
        ClassLoader hidingSql = new HidingClassLoader(
                getClass().getClassLoader(),
                List.of(
                        "io.github.wadiobao.dboptz.sql.",
                        "io.github.wadiobao.dboptz.jdbc.",
                        "io.github.wadiobao.dboptz.dialect.",
                        "net.sf.jsqlparser."),
                List.of());

        Map<String, Object> props = Map.ofEntries(
                Map.entry("db-optz.rules.MONGO_GUARD_EMPTY_FILTER_WRITE", "ENFORCE"),
                Map.entry("db-optz.rules.MONGO_GUARD_TENANT_ISOLATION", "ENFORCE"),
                Map.entry("db-optz.mongo.tenant.enabled", "true"),
                Map.entry("db-optz.mongo.tenant.tenant-field", "tenantId"),
                Map.entry("db-optz.mongo.tenant.tenant-collections[0]", "orders"),
                Map.entry("db-optz.mongo.tenant.require-tenant-context", "true"),
                Map.entry("db-optz.packs.optimizer.enabled", "true"));

        withContextClassLoader(hidingSql, () -> {
            try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
                ctx.setClassLoader(hidingSql);
                ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("mongo-only", props));
                ctx.register(
                        DbOptzKernelAutoConfiguration.class,
                        DbOptzSqlAutoConfiguration.class,
                        DbOptzMongoAutoConfiguration.class,
                        MongoOnlyStubConfig.class);
                ctx.refresh();

                // SQL auto-configuration must be completely skipped (only mongodb contributor active)
                assertThat(ctx.getBeansOfType(OptzRuleContributor.class).values())
                        .extracting(OptzRuleContributor::engine)
                        .containsExactly("mongodb");

                DbOptzActuatorEndpoint actuator = ctx.getBean(DbOptzActuatorEndpoint.class);
                Map<String, Object> status = actuator.status();
                assertThat(status).doesNotContainKey("parserCache");

                @SuppressWarnings("unchecked")
                List<Map<String, Object>> rules = (List<Map<String, Object>>) status.get("rules");
                assertThat(rules).extracting(r -> r.get("engine") + ":" + r.get("id"))
                        .contains(
                                "mongodb:MONGO_GUARD_EMPTY_FILTER_WRITE",
                                "mongodb:MONGO_GUARD_TENANT_ISOLATION",
                                "mongodb:MONGO_OPT_UNINDEXED_LOOKUP")
                        .noneMatch(s -> s.startsWith("sql:"));

                // Runtime Anti-IDOR from db-optz-pack-saas works with zero SQL classes visible!
                MongoClient client = ctx.getBean(MongoClient.class);
                assertThat(SmartMongoClientProxy.isWrapped(client)).isTrue();
                MongoCollection<Document> orders = client.getDatabase("app").getCollection("orders");
                try (OptzTenantContext.Scope ignored = OptzTenantContext.open("tenant-1")) {
                    orders.find(Filters.eq("tenantId", "tenant-1")).first();
                    assertThatThrownBy(() -> orders.find(Filters.eq("tenantId", "tenant-2")).first())
                            .isInstanceOf(MongoGuardViolationException.class)
                            .hasMessageContaining("IDOR");
                }
            }
        });
    }

    @Test
    void sqlOnlyContextBootsCleanlyWithAllMongoClassesHidden() throws Exception {
        ClassLoader hidingMongo = new HidingClassLoader(
                getClass().getClassLoader(),
                List.of(
                        "io.github.wadiobao.dboptz.mongo.",
                        "com.mongodb.",
                        "org.bson.",
                        "org.springframework.data.mongodb."),
                List.of());

        Map<String, Object> props = Map.of(
                "db-optz.default-mode", "ENFORCE",
                "db-optz.metadata.enabled", "false",
                "db-optz.packs.optimizer.enabled", "true");

        withContextClassLoader(hidingMongo, () -> {
            try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
                ctx.setClassLoader(hidingMongo);
                ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("sql-only", props));
                ctx.register(
                        SqlOnlyStubConfig.class,
                        DbOptzKernelAutoConfiguration.class,
                        DbOptzSqlAutoConfiguration.class,
                        DbOptzMongoAutoConfiguration.class);
                ctx.refresh();

                // Mongo auto-configuration must be completely skipped (only sql contributor active)
                assertThat(ctx.getBeansOfType(OptzRuleContributor.class).values())
                        .extracting(OptzRuleContributor::engine)
                        .containsExactly("sql");

                DbOptzActuatorEndpoint actuator = ctx.getBean(DbOptzActuatorEndpoint.class);
                Map<String, Object> status = actuator.status();
                assertThat(status).containsKey("parserCache");

                @SuppressWarnings("unchecked")
                List<Map<String, Object>> rules = (List<Map<String, Object>>) status.get("rules");
                assertThat(rules).extracting(r -> r.get("engine") + ":" + r.get("id"))
                        .contains(
                                "sql:GUARD_WRITE_WITHOUT_WHERE",
                                "sql:OPT_CORRELATED_SELECT_SUBQUERY")
                        .noneMatch(s -> s.startsWith("mongodb:"));

                DataSource ds = ctx.getBean(DataSource.class);
                assertThat(ds).isInstanceOf(SmartDataSourceProxy.class);
                try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                    assertThatThrownBy(() -> s.executeUpdate("DELETE FROM orders"))
                            .isInstanceOf(SqlGuardViolationException.class);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        });
    }

    @Test
    void mongoFailsFastWhenTenantOrAiSandboxEnabledWithoutMatchingPackPlugin() {
        ClassLoader hidingMongoPacks = new HidingClassLoader(
                getClass().getClassLoader(),
                List.of("io.github.wadiobao.dboptz.pack."),
                List.of("META-INF/services/io.github.wadiobao.dboptz.mongo.api.pack.MongoRulePack"));

        // 1. Core MongoDB works cleanly without any pack plugins installed
        withContextClassLoader(hidingMongoPacks, () -> {
            try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
                ctx.setClassLoader(hidingMongoPacks);
                ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("mongo-core", Map.of(
                        "db-optz.rules.MONGO_GUARD_EMPTY_FILTER_WRITE", "ENFORCE")));
                ctx.register(
                        DbOptzKernelAutoConfiguration.class,
                        DbOptzMongoAutoConfiguration.class,
                        MongoOnlyStubConfig.class);
                ctx.refresh();

                OptzRuleContributor contributor = ctx.getBean(OptzRuleContributor.class);
                assertThat(contributor.knownRuleIds())
                        .contains("MONGO_GUARD_EMPTY_FILTER_WRITE")
                        .doesNotContain("MONGO_GUARD_TENANT_ISOLATION", "MONGO_GUARD_AI_SANDBOX");
            }
        });

        // 2. Enabling tenant isolation without db-optz-pack-saas MUST fail fast
        withContextClassLoader(hidingMongoPacks, () ->
                assertThatThrownBy(() -> {
                    try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
                        ctx.setClassLoader(hidingMongoPacks);
                        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("missing-saas", Map.of(
                                "db-optz.mongo.tenant.enabled", "true")));
                        ctx.register(
                                DbOptzKernelAutoConfiguration.class,
                                DbOptzMongoAutoConfiguration.class,
                                MongoOnlyStubConfig.class);
                        ctx.refresh();
                    }
                })
                        .hasRootCauseInstanceOf(IllegalStateException.class)
                        .hasStackTraceContaining("db-optz-pack-saas"));

        // 3. Enabling AI sandbox without db-optz-pack-ai-sandbox MUST fail fast
        withContextClassLoader(hidingMongoPacks, () ->
                assertThatThrownBy(() -> {
                    try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
                        ctx.setClassLoader(hidingMongoPacks);
                        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("missing-ai", Map.of(
                                "db-optz.mongo.ai-sandbox.enabled", "true")));
                        ctx.register(
                                DbOptzKernelAutoConfiguration.class,
                                DbOptzMongoAutoConfiguration.class,
                                MongoOnlyStubConfig.class);
                        ctx.refresh();
                    }
                })
                        .hasRootCauseInstanceOf(IllegalStateException.class)
                        .hasStackTraceContaining("db-optz-pack-ai-sandbox"));
    }

    private static void assertClassTreeFreeOfForbiddenTypes(Class<?> clazz) {
        for (Field f : clazz.getDeclaredFields()) {
            assertTypeNotForbidden(clazz.getSimpleName() + "." + f.getName(), f.getType());
        }
        for (Constructor<?> c : clazz.getDeclaredConstructors()) {
            for (Class<?> pt : c.getParameterTypes()) {
                assertTypeNotForbidden(clazz.getSimpleName() + ".<init>", pt);
            }
        }
        for (Method m : clazz.getDeclaredMethods()) {
            assertTypeNotForbidden(clazz.getSimpleName() + "." + m.getName() + " return", m.getReturnType());
            for (Class<?> pt : m.getParameterTypes()) {
                assertTypeNotForbidden(clazz.getSimpleName() + "." + m.getName() + " param", pt);
            }
        }
        for (Class<?> nested : clazz.getDeclaredClasses()) {
            assertClassTreeFreeOfForbiddenTypes(nested);
        }
    }

    private static void assertTypeNotForbidden(String location, Class<?> type) {
        String name = type.getName();
        for (String prefix : FORBIDDEN_CORE_PREFIXES) {
            assertThat(name)
                    .as("Pure-kernel class member %s must not reference %s", location, name)
                    .doesNotStartWith(prefix);
        }
    }

    private static void withContextClassLoader(ClassLoader cl, Runnable action) {
        Thread t = Thread.currentThread();
        ClassLoader prev = t.getContextClassLoader();
        t.setContextClassLoader(cl);
        try {
            action.run();
        } finally {
            t.setContextClassLoader(prev);
        }
    }

    private static final class HidingClassLoader extends ClassLoader {

        private final List<String> hiddenClassPrefixes;
        private final List<String> hiddenResourcePaths;

        HidingClassLoader(ClassLoader parent, List<String> hiddenClassPrefixes, List<String> hiddenResourcePaths) {
            super(parent);
            this.hiddenClassPrefixes = hiddenClassPrefixes;
            this.hiddenResourcePaths = hiddenResourcePaths;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            for (String prefix : hiddenClassPrefixes) {
                if (name.startsWith(prefix)) {
                    throw new ClassNotFoundException("Hidden by HidingClassLoader: " + name);
                }
            }
            return super.loadClass(name, resolve);
        }

        @Override
        public URL getResource(String name) {
            if (isHiddenResource(name)) {
                return null;
            }
            return super.getResource(name);
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            if (isHiddenResource(name)) {
                return Collections.emptyEnumeration();
            }
            return super.getResources(name);
        }

        private boolean isHiddenResource(String name) {
            if (hiddenResourcePaths.contains(name)) {
                return true;
            }
            String asClassName = name.replace('/', '.');
            for (String prefix : hiddenClassPrefixes) {
                if (asClassName.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }
    }

    @Configuration
    static class MongoOnlyStubConfig {
        @Bean
        @SuppressWarnings("unchecked")
        MongoClient mongoClient() {
            ClassLoader cl = MongoOnlyStubConfig.class.getClassLoader();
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
    }

    @Configuration
    static class SqlOnlyStubConfig {
        @Bean
        DataSource dataSource() {
            ClassLoader cl = SqlOnlyStubConfig.class.getClassLoader();
            Statement stmt = (Statement) Proxy.newProxyInstance(
                    cl, new Class<?>[] {Statement.class}, (p, m, a) -> defaultReturn(m));
            Connection conn = (Connection) Proxy.newProxyInstance(
                    cl, new Class<?>[] {Connection.class},
                    (p, m, a) -> "createStatement".equals(m.getName()) ? stmt : defaultReturn(m));
            return (DataSource) Proxy.newProxyInstance(
                    cl, new Class<?>[] {DataSource.class},
                    (p, m, a) -> "getConnection".equals(m.getName()) ? conn : defaultReturn(m));
        }
    }

    private static Object defaultReturn(Method m) {
        if ("hashCode".equals(m.getName())) {
            return System.identityHashCode(m);
        }
        if ("equals".equals(m.getName())) {
            return Boolean.FALSE;
        }
        if ("toString".equals(m.getName())) {
            return "BoundaryStub";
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
