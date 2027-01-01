package io.github.wadiobao.dboptz.mongo.proxy;

import com.mongodb.ExplainVerbosity;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoNamespace;
import com.mongodb.client.AggregateIterable;
import com.mongodb.client.ClientSession;
import com.mongodb.client.DistinctIterable;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCluster;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.MongoIterable;
import com.mongodb.client.model.Collation;
import com.mongodb.client.model.CountOptions;
import com.mongodb.client.model.DeleteManyModel;
import com.mongodb.client.model.DeleteOneModel;
import com.mongodb.client.model.DeleteOptions;
import com.mongodb.client.model.FindOneAndDeleteOptions;
import com.mongodb.client.model.FindOneAndReplaceOptions;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.InsertOneModel;
import com.mongodb.client.model.ReplaceOneModel;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.UpdateManyModel;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.WriteModel;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationKind;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleEngine;
import io.github.wadiobao.dboptz.mongo.explain.MongoAsyncExplainAnalyzer;
import io.github.wadiobao.dboptz.mongo.internal.BsonAnalyzer;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.bson.codecs.configuration.CodecRegistry;
import org.bson.conversions.Bson;

/**
 * Package-private JDK dynamic proxy handlers enforcing fail-closed evaluation across
 * {@code MongoClient}/{@link MongoCluster}, {@link MongoDatabase}, {@link MongoCollection}, and
 * lazy MongoDB iterables ({@link FindIterable}, {@link AggregateIterable},
 * {@link DistinctIterable}, and mapped {@link MongoIterable}).
 */
final class SmartMongoProxyHandlers {

    private static final Set<String> TERMINAL_ITERABLE_METHODS = Set.of(
            "iterator", "cursor", "first", "into", "forEach", "spliterator", "toCollection");

    private static final Set<String> COLLECTION_INDEX_DDL_METHODS = Set.of(
            "createIndex", "createIndexes", "dropIndex", "dropIndexes",
            "createSearchIndex", "createSearchIndexes", "updateSearchIndex", "dropSearchIndex");

    private SmartMongoProxyHandlers() {
    }

    /** Package-private delegate accessor used solely for {@code equals} identity without public unwrap. */
    private interface InternalDelegateHolder {
        Object internalDelegate();
    }

    private static Object invokeDelegate(Object delegate, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
            throw e.getTargetException();
        }
    }

    private static Object invokeObjectMethod(Object proxy, Object delegate, Method method, Object[] args) {
        String name = method.getName();
        if ("equals".equals(name)) {
            Object other = args != null && args.length == 1 ? args[0] : null;
            if (proxy == other) {
                return Boolean.TRUE;
            }
            if (other != null && Proxy.isProxyClass(other.getClass())
                    && Proxy.getInvocationHandler(other) instanceof InternalDelegateHolder holder) {
                return delegate.equals(holder.internalDelegate());
            }
            return Boolean.FALSE;
        }
        if ("hashCode".equals(name)) {
            return delegate.hashCode();
        }
        return "DbOptzMongoProxy(" + delegate + ")";
    }

    // -------------------------------------------------------------------------
    // MongoClientHandler (handles both MongoClient and MongoCluster.with*())
    // -------------------------------------------------------------------------

    static final class MongoClientHandler implements InvocationHandler, InternalDelegateHolder {

        private final MongoCluster delegate;
        private final MongoRuleEngine engine;
        private final BsonAnalyzer analyzer;

        MongoClientHandler(MongoCluster delegate, MongoRuleEngine engine, BsonAnalyzer analyzer) {
            this.delegate = delegate;
            this.engine = engine;
            this.analyzer = analyzer;
        }

        @Override
        public Object internalDelegate() {
            return delegate;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return invokeObjectMethod(proxy, delegate, method, args);
            }
            String name = method.getName();
            if ("watch".equals(name)) {
                ClientSession session = extractSession(args);
                List<? extends Bson> pipeline = extractBsonList(args);
                MongoOperationInfo op = analyzer.analyzeWatchOp("", "", pipeline, delegate.getCodecRegistry());
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }
            Object result = invokeDelegate(delegate, method, args);
            if ("getDatabase".equals(name) && result instanceof MongoDatabase db) {
                return SmartMongoClientProxy.wrapDatabase(db, engine, analyzer);
            }
            if (name.startsWith("with") && result instanceof MongoCluster nextCluster) {
                return SmartMongoClientProxy.wrapCluster(nextCluster, engine, analyzer);
            }
            return result;
        }
    }

    // -------------------------------------------------------------------------
    // MongoDatabaseHandler
    // -------------------------------------------------------------------------

    static final class MongoDatabaseHandler implements InvocationHandler, InternalDelegateHolder {

        private final MongoDatabase delegate;
        private final MongoRuleEngine engine;
        private final BsonAnalyzer analyzer;
        private final String dbName;
        private final CodecRegistry codecs;

        MongoDatabaseHandler(MongoDatabase delegate, MongoRuleEngine engine, BsonAnalyzer analyzer) {
            this.delegate = delegate;
            this.engine = engine;
            this.analyzer = analyzer;
            this.dbName = safeDbName(delegate);
            this.codecs = safeCodecRegistry(delegate);
        }

        @Override
        public Object internalDelegate() {
            return delegate;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return invokeObjectMethod(proxy, delegate, method, args);
            }
            String name = method.getName();

            if ("drop".equals(name)) {
                ClientSession session = extractSession(args);
                MongoOperationInfo op = analyzer.analyzeSimpleOp(
                        MongoOperationKind.DROP_DATABASE, dbName, "");
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }

            if ("watch".equals(name)) {
                ClientSession session = extractSession(args);
                List<? extends Bson> pipeline = extractBsonList(args);
                MongoOperationInfo op = analyzer.analyzeWatchOp(
                        dbName, "", pipeline, codecs);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }

            if ("createCollection".equals(name)) {
                ClientSession session = extractSession(args);
                String collName = extractStringArg(args, session != null ? 1 : 0);
                MongoOperationInfo op = analyzer.analyzeDdlOp(
                        dbName, collName, Set.of(), Set.of(), false, null, codecs);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }

            if ("createView".equals(name)) {
                ClientSession session = extractSession(args);
                int base = session != null ? 1 : 0;
                String viewName = extractStringArg(args, base);
                String viewOn = extractStringArg(args, base + 1);
                List<? extends Bson> pipeline = extractBsonList(args);
                Set<String> targets = new LinkedHashSet<>();
                if (viewName != null && !viewName.isEmpty()) {
                    targets.add(viewName);
                }
                if (viewOn != null && !viewOn.isEmpty()) {
                    targets.add(viewOn);
                }
                MongoOperationInfo op = analyzer.analyzeDdlOp(
                        dbName, viewOn, targets, targets, false, pipeline, codecs);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }

            if ("runCommand".equals(name)) {
                ClientSession session = extractSession(args);
                Bson cmd = extractFirstBson(args);
                MongoOperationInfo op = analyzer.analyzeRunCommand(
                        dbName, cmd, codecs);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }

            if ("aggregate".equals(name)) {
                ClientSession session = extractSession(args);
                List<? extends Bson> pipeline = extractBsonList(args);
                Object result = invokeDelegate(delegate, method, args);
                if (result instanceof AggregateIterable<?> agg) {
                    return wrapAggregateIterable(agg, delegate, dbName, "",
                            pipeline, session, codecs, engine, analyzer);
                }
                return result;
            }

            Object result = invokeDelegate(delegate, method, args);
            if ("getCollection".equals(name) && result instanceof MongoCollection<?> coll) {
                return SmartMongoClientProxy.wrap(coll, delegate, engine, analyzer);
            }
            if (name.startsWith("with") && result instanceof MongoDatabase nextDb) {
                return SmartMongoClientProxy.wrapDatabase(nextDb, engine, analyzer);
            }
            return result;
        }
    }

    // -------------------------------------------------------------------------
    // MongoCollectionHandler
    // -------------------------------------------------------------------------

    static final class MongoCollectionHandler<T> implements InvocationHandler, InternalDelegateHolder {

        private final MongoCollection<T> delegate;
        private final MongoDatabase rawDatabase;
        private final MongoRuleEngine engine;
        private final BsonAnalyzer analyzer;
        private final String dbName;
        private final String collName;
        private final CodecRegistry codecs;

        MongoCollectionHandler(
                MongoCollection<T> delegate,
                MongoDatabase rawDatabase,
                MongoRuleEngine engine,
                BsonAnalyzer analyzer) {
            this.delegate = delegate;
            this.rawDatabase = rawDatabase;
            this.engine = engine;
            this.analyzer = analyzer;
            this.dbName = safeNamespaceDb(delegate);
            this.collName = safeNamespaceColl(delegate);
            this.codecs = safeCodecRegistry(delegate);
        }

        @Override
        public Object internalDelegate() {
            return delegate;
        }

        @Override
        @SuppressWarnings("unchecked")
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return invokeObjectMethod(proxy, delegate, method, args);
            }
            String name = method.getName();
            ClientSession session = extractSession(args);

            // Lazy iterables: capture full fluent chain and evaluate on EVERY terminal call.
            if ("find".equals(name)) {
                Bson filter = extractFirstBson(args);
                Object result = invokeDelegate(delegate, method, args);
                if (result instanceof FindIterable<?> fi) {
                    return wrapFindIterable(fi, rawDatabase, dbName, collName, filter, session, codecs, engine, analyzer);
                }
                return result;
            }
            if ("aggregate".equals(name)) {
                List<? extends Bson> pipeline = extractBsonList(args);
                Object result = invokeDelegate(delegate, method, args);
                if (result instanceof AggregateIterable<?> ai) {
                    return wrapAggregateIterable(ai, rawDatabase, dbName, collName, pipeline, session, codecs, engine, analyzer);
                }
                return result;
            }
            if ("distinct".equals(name)) {
                int base = session != null ? 1 : 0;
                String fieldName = extractStringArg(args, base);
                Bson filter = extractFirstBson(args);
                Object result = invokeDelegate(delegate, method, args);
                if (result instanceof DistinctIterable<?> di) {
                    return wrapDistinctIterable(di, dbName, collName, fieldName, filter, session, codecs, engine, analyzer);
                }
                return result;
            }
            if ("watch".equals(name)) {
                List<? extends Bson> pipeline = extractBsonList(args);
                MongoOperationInfo op = analyzer.analyzeWatchOp(dbName, collName, pipeline, codecs);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }
            if ("mapReduce".equals(name)) {
                MongoOperationInfo op = analyzer.analyzeSimpleOp(MongoOperationKind.MAP_REDUCE, dbName, collName);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }

            // DDL / Rename / Index mutations
            if ("renameCollection".equals(name)) {
                MongoNamespace targetNs = extractOfType(args, MongoNamespace.class);
                Set<String> targets = new LinkedHashSet<>();
                if (!collName.isEmpty()) {
                    targets.add(collName);
                }
                if (targetNs != null && targetNs.getCollectionName() != null) {
                    targets.add(targetNs.getCollectionName());
                }
                MongoOperationInfo op = analyzer.analyzeDdlOp(
                        dbName, collName, targets, targets, true, null, codecs);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }
            if (COLLECTION_INDEX_DDL_METHODS.contains(name)) {
                boolean destructive = "dropIndexes".equals(name);
                MongoOperationInfo op = analyzer.analyzeDdlOp(
                        dbName, collName, Set.of(), Set.of(), destructive, null, codecs);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }

            // Immediate reads & counts
            if ("countDocuments".equals(name)) {
                Bson filter = extractFirstBson(args);
                CountOptions opts = extractOfType(args, CountOptions.class);
                Integer limit = opts != null && opts.getLimit() > 0 ? opts.getLimit() : null;
                Integer skip = opts != null && opts.getSkip() > 0 ? opts.getSkip() : null;
                boolean hasCollation = opts != null && opts.getCollation() != null;
                MongoOperationInfo op = analyzer.analyzeFilterOp(
                        MongoOperationKind.COUNT, dbName, collName, filter, null, limit, skip, hasCollation, codecs);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }
            if ("estimatedDocumentCount".equals(name)) {
                MongoOperationInfo op = analyzer.analyzeSimpleOp(MongoOperationKind.ESTIMATED_COUNT, dbName, collName);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }

            // Immediate destructive & write operations
            if ("drop".equals(name)) {
                MongoOperationInfo op = analyzer.analyzeSimpleOp(MongoOperationKind.DROP_COLLECTION, dbName, collName);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }
            if ("deleteOne".equals(name) || "deleteMany".equals(name)) {
                MongoOperationKind kind = "deleteOne".equals(name)
                        ? MongoOperationKind.DELETE_ONE : MongoOperationKind.DELETE_MANY;
                Bson filter = extractFirstBson(args);
                DeleteOptions opts = extractOfType(args, DeleteOptions.class);
                boolean hasCollation = opts != null && opts.getCollation() != null;
                MongoOperationInfo op = analyzer.analyzeFilterOp(
                        kind, dbName, collName, filter, null, null, null, hasCollation, codecs);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }
            if ("updateOne".equals(name) || "updateMany".equals(name)) {
                MongoOperationKind kind = "updateOne".equals(name)
                        ? MongoOperationKind.UPDATE_ONE : MongoOperationKind.UPDATE_MANY;
                int base = session != null ? 1 : 0;
                Bson filter = argAsBson(args, base);
                Bson updateDoc = argAsBson(args, base + 1);
                List<? extends Bson> updatePipeline = updateDoc == null ? argAsBsonList(args, base + 1) : null;
                UpdateOptions opts = extractOfType(args, UpdateOptions.class);
                boolean upsert = opts != null && opts.isUpsert();
                boolean hasCollation = opts != null && opts.getCollation() != null;
                List<? extends Bson> arrayFilters = opts != null ? opts.getArrayFilters() : null;
                MongoOperationInfo op = analyzer.analyzeUpdateOp(
                        kind, dbName, collName, filter, updateDoc, updatePipeline, arrayFilters, upsert, hasCollation, codecs);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }
            if ("replaceOne".equals(name)) {
                int base = session != null ? 1 : 0;
                Bson filter = argAsBson(args, base);
                Object replacement = args != null && args.length > base + 1 ? args[base + 1] : null;
                ReplaceOptions opts = extractOfType(args, ReplaceOptions.class);
                boolean upsert = opts != null && opts.isUpsert();
                boolean hasCollation = opts != null && opts.getCollation() != null;
                MongoOperationInfo op = analyzer.analyzeReplaceOp(
                        MongoOperationKind.REPLACE_ONE, dbName, collName, filter, replacement, upsert, hasCollation, codecs);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }
            if ("findOneAndDelete".equals(name)) {
                Bson filter = extractFirstBson(args);
                FindOneAndDeleteOptions opts = extractOfType(args, FindOneAndDeleteOptions.class);
                boolean hasCollation = opts != null && opts.getCollation() != null;
                MongoOperationInfo op = analyzer.analyzeFilterOp(
                        MongoOperationKind.FIND_ONE_AND_DELETE, dbName, collName, filter,
                        opts != null ? opts.getProjection() : null, null, null, hasCollation, codecs);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }
            if ("findOneAndUpdate".equals(name)) {
                int base = session != null ? 1 : 0;
                Bson filter = argAsBson(args, base);
                Bson updateDoc = argAsBson(args, base + 1);
                List<? extends Bson> updatePipeline = updateDoc == null ? argAsBsonList(args, base + 1) : null;
                FindOneAndUpdateOptions opts = extractOfType(args, FindOneAndUpdateOptions.class);
                boolean upsert = opts != null && opts.isUpsert();
                boolean hasCollation = opts != null && opts.getCollation() != null;
                List<? extends Bson> arrayFilters = opts != null ? opts.getArrayFilters() : null;
                MongoOperationInfo op = analyzer.analyzeUpdateOp(
                        MongoOperationKind.FIND_ONE_AND_UPDATE, dbName, collName,
                        filter, updateDoc, updatePipeline, arrayFilters, upsert, hasCollation, codecs);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }
            if ("findOneAndReplace".equals(name)) {
                int base = session != null ? 1 : 0;
                Bson filter = argAsBson(args, base);
                Object replacement = args != null && args.length > base + 1 ? args[base + 1] : null;
                FindOneAndReplaceOptions opts = extractOfType(args, FindOneAndReplaceOptions.class);
                boolean upsert = opts != null && opts.isUpsert();
                boolean hasCollation = opts != null && opts.getCollation() != null;
                MongoOperationInfo op = analyzer.analyzeReplaceOp(
                        MongoOperationKind.FIND_ONE_AND_REPLACE, dbName, collName,
                        filter, replacement, upsert, hasCollation, codecs);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }
            if ("insertOne".equals(name)) {
                int base = session != null ? 1 : 0;
                Object doc = args != null && args.length > base ? args[base] : null;
                MongoOperationInfo op = analyzer.analyzeInsertOp(
                        MongoOperationKind.INSERT_ONE, dbName, collName,
                        doc == null ? List.of() : List.of(doc), codecs);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }
            if ("insertMany".equals(name)) {
                int base = session != null ? 1 : 0;
                List<?> docs = (args != null && args.length > base && args[base] instanceof List<?> l) ? l : List.of();
                MongoOperationInfo op = analyzer.analyzeInsertOp(
                        MongoOperationKind.INSERT_MANY, dbName, collName, docs, codecs);
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }
            if ("bulkWrite".equals(name)) {
                int base = session != null ? 1 : 0;
                List<? extends WriteModel<?>> models = (args != null && args.length > base && args[base] instanceof List<?> l)
                        ? (List<? extends WriteModel<?>>) l : List.of();
                evaluateBulkWrite(models, dbName, collName, codecs, session);
                return invokeDelegate(delegate, method, args);
            }

            // Transitive re-wrapping on all with* mutators so callers can never escape the proxy.
            Object result = invokeDelegate(delegate, method, args);
            if (name.startsWith("with") && result instanceof MongoCollection<?> nextColl) {
                return SmartMongoClientProxy.wrap(nextColl, rawDatabase, engine, analyzer);
            }
            return result;
        }

        private void evaluateBulkWrite(
                List<? extends WriteModel<?>> models,
                String dbName,
                String collName,
                CodecRegistry codecs,
                ClientSession session) {
            if (models == null || models.isEmpty()) {
                return;
            }
            for (WriteModel<?> model : models) {
                if (model instanceof InsertOneModel<?> ins) {
                    MongoOperationInfo op = analyzer.analyzeInsertOp(
                            MongoOperationKind.INSERT_ONE, dbName, collName, List.of(ins.getDocument()), codecs);
                    engine.evaluate(op, session);
                } else if (model instanceof DeleteOneModel<?> del) {
                    DeleteOptions opts = del.getOptions();
                    boolean hasCollation = opts != null && opts.getCollation() != null;
                    MongoOperationInfo op = analyzer.analyzeFilterOp(
                            MongoOperationKind.DELETE_ONE, dbName, collName, del.getFilter(),
                            null, null, null, hasCollation, codecs);
                    engine.evaluate(op, session);
                } else if (model instanceof DeleteManyModel<?> del) {
                    DeleteOptions opts = del.getOptions();
                    boolean hasCollation = opts != null && opts.getCollation() != null;
                    MongoOperationInfo op = analyzer.analyzeFilterOp(
                            MongoOperationKind.DELETE_MANY, dbName, collName, del.getFilter(),
                            null, null, null, hasCollation, codecs);
                    engine.evaluate(op, session);
                } else if (model instanceof UpdateOneModel<?> upd) {
                    UpdateOptions opts = upd.getOptions();
                    boolean upsert = opts != null && opts.isUpsert();
                    boolean hasCollation = opts != null && opts.getCollation() != null;
                    MongoOperationInfo op = analyzer.analyzeUpdateOp(
                            MongoOperationKind.UPDATE_ONE, dbName, collName, upd.getFilter(),
                            upd.getUpdate(), upd.getUpdatePipeline(),
                            opts != null ? opts.getArrayFilters() : null, upsert, hasCollation, codecs);
                    engine.evaluate(op, session);
                } else if (model instanceof UpdateManyModel<?> upd) {
                    UpdateOptions opts = upd.getOptions();
                    boolean upsert = opts != null && opts.isUpsert();
                    boolean hasCollation = opts != null && opts.getCollation() != null;
                    MongoOperationInfo op = analyzer.analyzeUpdateOp(
                            MongoOperationKind.UPDATE_MANY, dbName, collName, upd.getFilter(),
                            upd.getUpdate(), upd.getUpdatePipeline(),
                            opts != null ? opts.getArrayFilters() : null, upsert, hasCollation, codecs);
                    engine.evaluate(op, session);
                } else if (model instanceof ReplaceOneModel<?> rep) {
                    ReplaceOptions opts = rep.getReplaceOptions();
                    boolean upsert = opts != null && opts.isUpsert();
                    boolean hasCollation = opts != null && opts.getCollation() != null;
                    MongoOperationInfo op = analyzer.analyzeReplaceOp(
                            MongoOperationKind.REPLACE_ONE, dbName, collName, rep.getFilter(),
                            rep.getReplacement(), upsert, hasCollation, codecs);
                    engine.evaluate(op, session);
                } else {
                    MongoOperationInfo op = analyzer.analyzeSimpleOp(MongoOperationKind.BULK_WRITE, dbName, collName);
                    engine.evaluate(op, session);
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Mapped MongoIterable Wrapper (prevents map() + mutate() bypass)
    // -------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static <U> MongoIterable<U> wrapMappedIterable(MongoIterable<U> delegate, Runnable beforeTerminal) {
        return (MongoIterable<U>) Proxy.newProxyInstance(
                MongoIterable.class.getClassLoader(),
                new Class<?>[] {MongoIterable.class, DbOptzMongoProxy.class},
                new MappedIterableHandler<>(delegate, beforeTerminal));
    }

    private static final class MappedIterableHandler<U> implements InvocationHandler, InternalDelegateHolder {
        private final MongoIterable<U> delegate;
        private final Runnable beforeTerminal;

        MappedIterableHandler(MongoIterable<U> delegate, Runnable beforeTerminal) {
            this.delegate = delegate;
            this.beforeTerminal = beforeTerminal;
        }

        @Override
        public Object internalDelegate() {
            return delegate;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return invokeObjectMethod(proxy, delegate, method, args);
            }
            String name = method.getName();
            if ("map".equals(name)) {
                Object mapped = invokeDelegate(delegate, method, args);
                return mapped instanceof MongoIterable<?> next
                        ? wrapMappedIterable(next, beforeTerminal) : mapped;
            }
            if (TERMINAL_ITERABLE_METHODS.contains(name)) {
                beforeTerminal.run();
            }
            Object result = invokeDelegate(delegate, method, args);
            return result == delegate ? proxy : result;
        }
    }

    // -------------------------------------------------------------------------
    // Lazy FindIterableHandler
    // -------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static <T> FindIterable<T> wrapFindIterable(
            FindIterable<T> delegate,
            MongoDatabase rawDatabase,
            String dbName,
            String collName,
            Bson initialFilter,
            ClientSession session,
            CodecRegistry codecs,
            MongoRuleEngine engine,
            BsonAnalyzer analyzer) {
        return (FindIterable<T>) Proxy.newProxyInstance(
                FindIterable.class.getClassLoader(),
                new Class<?>[] {FindIterable.class, DbOptzMongoProxy.class},
                new FindIterableHandler<>(delegate, rawDatabase, dbName, collName, initialFilter, session, codecs, engine, analyzer));
    }

    private static final class FindIterableHandler<T> implements InvocationHandler, InternalDelegateHolder {

        private final FindIterable<T> delegate;
        private final MongoDatabase rawDatabase;
        private final String dbName;
        private final String collName;
        private final ClientSession session;
        private final CodecRegistry codecs;
        private final MongoRuleEngine engine;
        private final BsonAnalyzer analyzer;

        private Bson filter;
        private Bson projection;
        private Bson sort;
        private Bson letVars;
        private Integer limit;
        private Integer skip;
        private Collation collation;
        private boolean hasCollation;

        FindIterableHandler(
                FindIterable<T> delegate,
                MongoDatabase rawDatabase,
                String dbName,
                String collName,
                Bson initialFilter,
                ClientSession session,
                CodecRegistry codecs,
                MongoRuleEngine engine,
                BsonAnalyzer analyzer) {
            this.delegate = delegate;
            this.rawDatabase = rawDatabase;
            this.dbName = dbName;
            this.collName = collName;
            this.filter = initialFilter;
            this.session = session;
            this.codecs = codecs;
            this.engine = engine;
            this.analyzer = analyzer;
        }

        @Override
        public Object internalDelegate() {
            return delegate;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return invokeObjectMethod(proxy, delegate, method, args);
            }
            String name = method.getName();

            // Capture fluent builder mutations (including explicit null resets!).
            if (args != null && args.length == 1) {
                if ("filter".equals(name)) {
                    this.filter = (Bson) args[0];
                } else if ("projection".equals(name)) {
                    this.projection = (Bson) args[0];
                } else if ("sort".equals(name)) {
                    this.sort = (Bson) args[0];
                } else if ("let".equals(name)) {
                    this.letVars = (Bson) args[0];
                } else if ("limit".equals(name) && args[0] instanceof Integer i) {
                    this.limit = i;
                } else if ("skip".equals(name) && args[0] instanceof Integer i) {
                    this.skip = i;
                } else if ("collation".equals(name)) {
                    this.collation = args[0] instanceof Collation c ? c : null;
                    this.hasCollation = args[0] != null;
                }
            }

            if ("map".equals(name)) {
                Object mapped = invokeDelegate(delegate, method, args);
                return mapped instanceof MongoIterable<?> mi
                        ? wrapMappedIterable(mi, () -> evaluateCurrent(false, true)) : mapped;
            }

            if ("explain".equals(name)) {
                ExplainVerbosity verbosity = extractOfType(args, ExplainVerbosity.class);
                boolean executionExplain = verbosity == null || verbosity != ExplainVerbosity.QUERY_PLANNER;
                evaluateCurrent(executionExplain, false);
                return invokeDelegate(delegate, method, args);
            }

            if (TERMINAL_ITERABLE_METHODS.contains(name)) {
                evaluateCurrent(false, true);
            }

            Object result = invokeDelegate(delegate, method, args);
            return result == delegate ? proxy : result;
        }

        private void evaluateCurrent(boolean executionExplain, boolean submitAsyncExplain) {
            MongoOperationInfo op = analyzer.analyzeFilterOp(
                    MongoOperationKind.FIND, dbName, collName,
                    filter, projection, sort, letVars, limit, skip, hasCollation, executionExplain, codecs);
            engine.evaluate(op, session);
            if (submitAsyncExplain) {
                maybeSubmitFindExplain(op);
            }
        }

        private void maybeSubmitFindExplain(MongoOperationInfo op) {
            MongoAsyncExplainAnalyzer explain = engine.explainAnalyzer();
            if (explain == null || !explain.isEnabled() || !op.parsed()
                    || rawDatabase == null || session != null || collName.isEmpty()) {
                return;
            }
            Bson capturedFilter = this.filter;
            Bson capturedSort = this.sort;
            Bson capturedProjection = this.projection;
            Bson capturedLet = this.letVars;
            Collation capturedCollation = this.collation;
            explain.submitIfEligible(rawDatabase, collName, () -> {
                BsonDocument cmd = new BsonDocument("find", new BsonString(collName));
                if (capturedFilter != null) {
                    cmd.append("filter", capturedFilter.toBsonDocument(BsonDocument.class, codecs));
                }
                if (capturedSort != null) {
                    cmd.append("sort", capturedSort.toBsonDocument(BsonDocument.class, codecs));
                }
                if (capturedProjection != null) {
                    cmd.append("projection", capturedProjection.toBsonDocument(BsonDocument.class, codecs));
                }
                if (capturedLet != null) {
                    cmd.append("let", capturedLet.toBsonDocument(BsonDocument.class, codecs));
                }
                if (capturedCollation != null) {
                    cmd.append("collation", capturedCollation.asDocument());
                }
                return cmd;
            }, op);
        }
    }

    // -------------------------------------------------------------------------
    // Lazy AggregateIterableHandler
    // -------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static <T> AggregateIterable<T> wrapAggregateIterable(
            AggregateIterable<T> delegate,
            MongoDatabase rawDatabase,
            String dbName,
            String collName,
            List<? extends Bson> pipeline,
            ClientSession session,
            CodecRegistry codecs,
            MongoRuleEngine engine,
            BsonAnalyzer analyzer) {
        return (AggregateIterable<T>) Proxy.newProxyInstance(
                AggregateIterable.class.getClassLoader(),
                new Class<?>[] {AggregateIterable.class, DbOptzMongoProxy.class},
                new AggregateIterableHandler<>(delegate, rawDatabase, dbName, collName, pipeline, session, codecs, engine, analyzer));
    }

    private static final class AggregateIterableHandler<T> implements InvocationHandler, InternalDelegateHolder {

        private final AggregateIterable<T> delegate;
        private final MongoDatabase rawDatabase;
        private final String dbName;
        private final String collName;
        private final List<? extends Bson> pipeline;
        private final ClientSession session;
        private final CodecRegistry codecs;
        private final MongoRuleEngine engine;
        private final BsonAnalyzer analyzer;

        private Collation collation;
        private boolean hasCollation;
        private Bson letVars;

        AggregateIterableHandler(
                AggregateIterable<T> delegate,
                MongoDatabase rawDatabase,
                String dbName,
                String collName,
                List<? extends Bson> pipeline,
                ClientSession session,
                CodecRegistry codecs,
                MongoRuleEngine engine,
                BsonAnalyzer analyzer) {
            this.delegate = delegate;
            this.rawDatabase = rawDatabase;
            this.dbName = dbName;
            this.collName = collName;
            this.pipeline = pipeline;
            this.session = session;
            this.codecs = codecs;
            this.engine = engine;
            this.analyzer = analyzer;
        }

        @Override
        public Object internalDelegate() {
            return delegate;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return invokeObjectMethod(proxy, delegate, method, args);
            }
            String name = method.getName();
            if (args != null && args.length == 1) {
                if ("collation".equals(name)) {
                    this.collation = args[0] instanceof Collation c ? c : null;
                    this.hasCollation = args[0] != null;
                } else if ("let".equals(name)) {
                    this.letVars = (Bson) args[0];
                }
            }
            if ("map".equals(name)) {
                Object mapped = invokeDelegate(delegate, method, args);
                return mapped instanceof MongoIterable<?> mi
                        ? wrapMappedIterable(mi, () -> evaluateCurrent(false, true)) : mapped;
            }
            if ("explain".equals(name)) {
                ExplainVerbosity verbosity = extractOfType(args, ExplainVerbosity.class);
                boolean executionExplain = verbosity == null || verbosity != ExplainVerbosity.QUERY_PLANNER;
                evaluateCurrent(executionExplain, false);
                return invokeDelegate(delegate, method, args);
            }
            if (TERMINAL_ITERABLE_METHODS.contains(name)) {
                evaluateCurrent(false, true);
            }
            Object result = invokeDelegate(delegate, method, args);
            return result == delegate ? proxy : result;
        }

        private void evaluateCurrent(boolean executionExplain, boolean submitAsyncExplain) {
            MongoOperationInfo op = analyzer.analyzeAggregateOp(
                    dbName, collName, pipeline, letVars, hasCollation, executionExplain, codecs);
            engine.evaluate(op, session);
            if (submitAsyncExplain) {
                maybeSubmitAggregateExplain(op);
            }
        }

        private void maybeSubmitAggregateExplain(MongoOperationInfo op) {
            MongoAsyncExplainAnalyzer explain = engine.explainAnalyzer();
            if (explain == null || !explain.isEnabled() || !op.parsed() || rawDatabase == null || session != null
                    || collName.isEmpty() || op.hasWritePipelineStage() || pipeline == null) {
                return;
            }
            Bson capturedLet = this.letVars;
            Collation capturedCollation = this.collation;
            explain.submitIfEligible(rawDatabase, collName, () -> {
                BsonArray arr = new BsonArray();
                for (Bson stage : pipeline) {
                    if (stage != null) {
                        arr.add(stage.toBsonDocument(BsonDocument.class, codecs));
                    }
                }
                BsonDocument cmd = new BsonDocument("aggregate", new BsonString(collName))
                        .append("pipeline", arr)
                        .append("cursor", new BsonDocument());
                if (capturedLet != null) {
                    cmd.append("let", capturedLet.toBsonDocument(BsonDocument.class, codecs));
                }
                if (capturedCollation != null) {
                    cmd.append("collation", capturedCollation.asDocument());
                }
                return cmd;
            }, op);
        }
    }

    // -------------------------------------------------------------------------
    // Lazy DistinctIterableHandler
    // -------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static <T> DistinctIterable<T> wrapDistinctIterable(
            DistinctIterable<T> delegate,
            String dbName,
            String collName,
            String fieldName,
            Bson initialFilter,
            ClientSession session,
            CodecRegistry codecs,
            MongoRuleEngine engine,
            BsonAnalyzer analyzer) {
        return (DistinctIterable<T>) Proxy.newProxyInstance(
                DistinctIterable.class.getClassLoader(),
                new Class<?>[] {DistinctIterable.class, DbOptzMongoProxy.class},
                new DistinctIterableHandler<>(delegate, dbName, collName, fieldName, initialFilter, session, codecs, engine, analyzer));
    }

    private static final class DistinctIterableHandler<T> implements InvocationHandler, InternalDelegateHolder {

        private final DistinctIterable<T> delegate;
        private final String dbName;
        private final String collName;
        private final String fieldName;
        private final ClientSession session;
        private final CodecRegistry codecs;
        private final MongoRuleEngine engine;
        private final BsonAnalyzer analyzer;

        private Bson filter;
        private boolean hasCollation;

        DistinctIterableHandler(
                DistinctIterable<T> delegate,
                String dbName,
                String collName,
                String fieldName,
                Bson initialFilter,
                ClientSession session,
                CodecRegistry codecs,
                MongoRuleEngine engine,
                BsonAnalyzer analyzer) {
            this.delegate = delegate;
            this.dbName = dbName;
            this.collName = collName;
            this.fieldName = fieldName;
            this.filter = initialFilter;
            this.session = session;
            this.codecs = codecs;
            this.engine = engine;
            this.analyzer = analyzer;
        }

        @Override
        public Object internalDelegate() {
            return delegate;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return invokeObjectMethod(proxy, delegate, method, args);
            }
            String name = method.getName();
            if (args != null && args.length == 1) {
                if ("filter".equals(name)) {
                    this.filter = (Bson) args[0];
                } else if ("collation".equals(name)) {
                    this.hasCollation = args[0] != null;
                }
            }
            if ("map".equals(name)) {
                Object mapped = invokeDelegate(delegate, method, args);
                return mapped instanceof MongoIterable<?> mi
                        ? wrapMappedIterable(mi, this::evaluateCurrent) : mapped;
            }
            if (TERMINAL_ITERABLE_METHODS.contains(name)) {
                evaluateCurrent();
            }
            Object result = invokeDelegate(delegate, method, args);
            return result == delegate ? proxy : result;
        }

        private void evaluateCurrent() {
            MongoOperationInfo op = analyzer.analyzeDistinctOp(
                    dbName, collName, fieldName, filter, hasCollation, codecs);
            engine.evaluate(op, session);
        }
    }

    // -------------------------------------------------------------------------
    // Argument Extraction Helpers
    // -------------------------------------------------------------------------

    private static ClientSession extractSession(Object[] args) {
        if (args != null && args.length > 0 && args[0] instanceof ClientSession cs) {
            return cs;
        }
        return null;
    }

    private static String extractStringArg(Object[] args, int index) {
        if (args != null && args.length > index && args[index] instanceof String s) {
            return s;
        }
        return "";
    }

    private static Bson extractFirstBson(Object[] args) {
        if (args == null) {
            return null;
        }
        for (Object arg : args) {
            if (arg instanceof Bson b) {
                return b;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<? extends Bson> extractBsonList(Object[] args) {
        if (args == null) {
            return List.of();
        }
        for (Object arg : args) {
            if (arg instanceof List<?> list) {
                return (List<? extends Bson>) list;
            }
        }
        return List.of();
    }

    private static Bson argAsBson(Object[] args, int index) {
        if (args != null && args.length > index && args[index] instanceof Bson b) {
            return b;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<? extends Bson> argAsBsonList(Object[] args, int index) {
        if (args != null && args.length > index && args[index] instanceof List<?> l) {
            return (List<? extends Bson>) l;
        }
        return null;
    }

    private static <E> E extractOfType(Object[] args, Class<E> type) {
        if (args == null) {
            return null;
        }
        for (Object arg : args) {
            if (type.isInstance(arg)) {
                return type.cast(arg);
            }
        }
        return null;
    }

    private static String safeDbName(MongoDatabase db) {
        try {
            String n = db.getName();
            return n == null ? "" : n;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static String safeNamespaceDb(MongoCollection<?> coll) {
        try {
            return coll.getNamespace() != null ? coll.getNamespace().getDatabaseName() : "";
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static String safeNamespaceColl(MongoCollection<?> coll) {
        try {
            return coll.getNamespace() != null ? coll.getNamespace().getCollectionName() : "";
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static CodecRegistry safeCodecRegistry(MongoDatabase db) {
        try {
            CodecRegistry r = db.getCodecRegistry();
            return r != null ? r : MongoClientSettings.getDefaultCodecRegistry();
        } catch (RuntimeException e) {
            return MongoClientSettings.getDefaultCodecRegistry();
        }
    }

    private static CodecRegistry safeCodecRegistry(MongoCollection<?> coll) {
        try {
            CodecRegistry r = coll.getCodecRegistry();
            return r != null ? r : MongoClientSettings.getDefaultCodecRegistry();
        } catch (RuntimeException e) {
            return MongoClientSettings.getDefaultCodecRegistry();
        }
    }
}
