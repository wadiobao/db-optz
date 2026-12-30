package io.github.wadiobao.dboptz.mongo.proxy;

/**
 * Pure marker interface implemented by all {@code db-optz-mongo} dynamic proxies
 * ({@code MongoClient}, {@code MongoCluster}, {@code MongoDatabase}, {@code MongoCollection}, and
 * wrapped iterables) to guarantee strictly idempotent wrapping without exposing any public
 * unaudited unwrap escape hatch.
 *
 * @since 0.5.0
 */
public interface DbOptzMongoProxy {
}
