package io.github.wadiobao.dboptz.mongo.proxy;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCluster;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleEngine;
import java.lang.reflect.Proxy;
import java.util.Objects;

/**
 * Public entry point for wrapping MongoDB sync driver interfaces ({@link MongoClient},
 * {@link MongoDatabase}, {@link MongoCollection}) with fail-closed {@code db-optz-mongo}
 * interception.
 *
 * <p>All {@code wrap(...)} methods are strictly idempotent: passing an already-wrapped
 * {@link DbOptzMongoProxy} returns the same instance unchanged, preventing double evaluation in
 * Spring Boot / Spring Data MongoDB setups.
 *
 * @since 0.5.0
 */
public final class SmartMongoClientProxy {

    private SmartMongoClientProxy() {
    }

    /** Wraps {@code delegate} so every database, cluster variant, and collection acquired from it is guarded. */
    public static MongoClient wrap(MongoClient delegate, MongoRuleEngine engine) {
        Objects.requireNonNull(delegate, "delegate");
        Objects.requireNonNull(engine, "engine");
        if (delegate instanceof DbOptzMongoProxy) {
            return delegate;
        }
        return (MongoClient) Proxy.newProxyInstance(
                MongoClient.class.getClassLoader(),
                new Class<?>[] {MongoClient.class, DbOptzMongoProxy.class},
                new SmartMongoProxyHandlers.MongoClientHandler(delegate, engine));
    }

    static MongoCluster wrapCluster(MongoCluster delegate, MongoRuleEngine engine) {
        Objects.requireNonNull(delegate, "delegate");
        Objects.requireNonNull(engine, "engine");
        if (delegate instanceof DbOptzMongoProxy) {
            return delegate;
        }
        if (delegate instanceof MongoClient client) {
            return wrap(client, engine);
        }
        return (MongoCluster) Proxy.newProxyInstance(
                MongoCluster.class.getClassLoader(),
                new Class<?>[] {MongoCluster.class, DbOptzMongoProxy.class},
                new SmartMongoProxyHandlers.MongoClientHandler(delegate, engine));
    }

    /** Wraps {@code delegate} so every collection, {@code runCommand}, {@code watch}, and DDL is guarded. */
    public static MongoDatabase wrap(MongoDatabase delegate, MongoRuleEngine engine) {
        Objects.requireNonNull(delegate, "delegate");
        Objects.requireNonNull(engine, "engine");
        if (delegate instanceof DbOptzMongoProxy) {
            return delegate;
        }
        return (MongoDatabase) Proxy.newProxyInstance(
                MongoDatabase.class.getClassLoader(),
                new Class<?>[] {MongoDatabase.class, DbOptzMongoProxy.class},
                new SmartMongoProxyHandlers.MongoDatabaseHandler(delegate, engine));
    }

    /** Wraps a standalone {@link MongoCollection} when no enclosing {@link MongoDatabase} is available. */
    public static <T> MongoCollection<T> wrap(MongoCollection<T> delegate, MongoRuleEngine engine) {
        return wrap(delegate, null, engine);
    }

    @SuppressWarnings("unchecked")
    static <T> MongoCollection<T> wrap(
            MongoCollection<T> delegate,
            MongoDatabase rawDatabase,
            MongoRuleEngine engine) {
        Objects.requireNonNull(delegate, "delegate");
        Objects.requireNonNull(engine, "engine");
        if (delegate instanceof DbOptzMongoProxy) {
            return delegate;
        }
        return (MongoCollection<T>) Proxy.newProxyInstance(
                MongoCollection.class.getClassLoader(),
                new Class<?>[] {MongoCollection.class, DbOptzMongoProxy.class},
                new SmartMongoProxyHandlers.MongoCollectionHandler<>(delegate, rawDatabase, engine));
    }

    /** Returns {@code true} if {@code candidate} is already wrapped by {@code db-optz-mongo}. */
    public static boolean isWrapped(Object candidate) {
        return candidate instanceof DbOptzMongoProxy;
    }
}
