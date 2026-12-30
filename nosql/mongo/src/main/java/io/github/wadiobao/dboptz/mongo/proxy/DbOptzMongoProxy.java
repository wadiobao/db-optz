package io.github.wadiobao.dboptz.mongo.proxy;

/**
 * Marker interface implemented by all {@code db-optz-mongo} dynamic proxies
 * ({@code MongoClient}, {@code MongoDatabase}, {@code MongoCollection}) to guarantee strictly
 * idempotent wrapping (zero double-evaluation when both {@code MongoClient} and Spring Data
 * {@code MongoDatabaseFactory} are post-processed).
 *
 * @since 0.5.0
 */
public interface DbOptzMongoProxy {

    /**
     * Returns the underlying unwrapped MongoDB driver instance (used internally by
     * {@code MongoAsyncExplainAnalyzer} to avoid recursive proxy invocation).
     *
     * @return underlying driver delegate
     */
    Object dbOptzUnwrap();
}
