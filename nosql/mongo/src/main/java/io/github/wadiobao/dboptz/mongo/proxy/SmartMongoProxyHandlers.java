package io.github.wadiobao.dboptz.mongo.proxy;

import com.mongodb.MongoClientSettings;
import com.mongodb.client.AggregateIterable;
import com.mongodb.client.ClientSession;
import com.mongodb.client.DistinctIterable;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MapReduceIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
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
import java.util.List;
import java.util.Set;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonString;
import org.bson.codecs.configuration.CodecRegistry;
import org.bson.conversions.Bson;

/**
 * Package-private JDK dynamic proxy handlers enforcing fail-closed evaluation across
 * {@link MongoClient}, {@link MongoDatabase}, {@link MongoCollection}, and lazy MongoDB iterables
 * ({@link FindIterable}, {@link AggregateIterable}, {@link DistinctIterable},
 * {@link MapReduceIterable}).
 */
final class SmartMongoProxyHandlers {

    private static final Set<String> TERMINAL_ITERABLE_METHODS = Set.of(
            "iterator", "cursor", "first", "into", "forEach", "spliterator", "map", "toCollection");

    private SmartMongoProxyHandlers() {
    }

    private static Object invokeDelegate(Object delegate, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(delegate, args);
        } catch (InvocationTargetException e) {
            throw e.getTargetException();
        }
    }

    private static boolean handleObjectMethod(Object proxy, Object delegate, Method method, Object[] args, Object[] resultHolder) {
        if (method.getDeclaringClass() == Object.class) {
            String name = method.getName();
            if ("equals".equals(name)) {
                Object other = args != null && args.length == 1 ? args[0] : null;
                resultHolder[0] = proxy == other || (other instanceof DbOptzMongoProxy p && delegate.equals(p.dbOptzUnwrap()));
                return true;
            }
            if ("hashCode".equals(name)) {
                resultHolder[0] = delegate.hashCode();
                return true;
            }
            if ("toString".equals(name)) {
                resultHolder[0] = "DbOptzMongoProxy(" + delegate + ")";
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // MongoClientHandler
    // -------------------------------------------------------------------------

    static final class MongoClientHandler implements InvocationHandler {

        private final MongoClient delegate;
        private final MongoRuleEngine engine;

        MongoClientHandler(MongoClient delegate, MongoRuleEngine engine) {
            this.delegate = delegate;
            this.engine = engine;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if ("dbOptzUnwrap".equals(method.getName()) && method.getParameterCount() == 0) {
                return delegate;
            }
            Object[] holder = new Object[1];
            if (handleObjectMethod(proxy, delegate, method, args, holder)) {
                return holder[0];
            }
            Object result = invokeDelegate(delegate, method, args);
            if ("getDatabase".equals(method.getName()) && result instanceof MongoDatabase db) {
                return SmartMongoClientProxy.wrap(db, engine);
            }
            return result;
        }
    }

    // -------------------------------------------------------------------------
    // MongoDatabaseHandler
    // -------------------------------------------------------------------------

    static final class MongoDatabaseHandler implements InvocationHandler {

        private final MongoDatabase delegate;
        private final MongoRuleEngine engine;
        private final BsonAnalyzer analyzer;

        MongoDatabaseHandler(MongoDatabase delegate, MongoRuleEngine engine) {
            this.delegate = delegate;
            this.engine = engine;
            this.analyzer = new BsonAnalyzer(engine.config());
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("dbOptzUnwrap".equals(name) && method.getParameterCount() == 0) {
                return delegate;
            }
            Object[] holder = new Object[1];
            if (handleObjectMethod(proxy, delegate, method, args, holder)) {
                return holder[0];
            }

            if ("drop".equals(name)) {
                ClientSession session = extractSession(args);
                MongoOperationInfo op = analyzer.analyzeSimpleOp(
                        MongoOperationKind.DROP_DATABASE, safeDbName(delegate), "");
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }

            if ("runCommand".equals(name)) {
                ClientSession session = extractSession(args);
                Bson cmd = extractFirstBson(args);
                MongoOperationInfo op = analyzer.analyzeRunCommand(
                        safeDbName(delegate), cmd, safeCodecRegistry(delegate));
                engine.evaluate(op, session);
                return invokeDelegate(delegate, method, args);
            }

            if ("aggregate".equals(name)) {
                ClientSession session = extractSession(args);
                List<? extends Bson> pipeline = extractBsonList(args);
                Object result = invokeDelegate(delegate, method, args);
                if (result instanceof AggregateIterable<?> agg) {
                    return wrapAggregateIterable(agg, delegate, safeDbName(delegate), "",
                            pipeline, session, safeCodecRegistry(delegate), engine, analyzer);
                }
                return result;
            }

            Object result = invokeDelegate(delegate, method, args);
            if ("getCollection".equals(name) && result instanceof MongoCollection<?> coll) {
                return SmartMongoClientProxy.wrap(coll, delegate, engine);
            }
            if (name.startsWith("with") && result instanceof MongoDatabase nextDb) {
                return SmartMongoClientProxy.wrap(nextDb, engine);
            }
            return result;
        }
    }

    // -------------------------------------------------------------------------
    // MongoCollectionHandler
    // -------------------------------------------------------------------------

    static final class MongoCollectionHandler<T> implements InvocationHandler {

        private final MongoCollection<T> delegate;
        private final MongoDatabase rawDatabase;
        private final MongoRuleEngine engine;
        private final BsonAnalyzer analyzer;

        MongoCollectionHandler(MongoCollection<T> delegate, MongoDatabase rawDatabase, MongoRuleEngine engine) {
            this.delegate = delegate;
            this.rawDatabase = rawDatabase;
            this.engine = engine;
            this.analyzer = new BsonAnalyzer(engine.config());
        }

        @Override
        @SuppressWarnings("unchecked")
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("dbOptzUnwrap".equals(name) && method.getParameterCount() == 0) {
                return delegate;
            }
            Object[] holder = new Object[1];
            if (handleObjectMethod(proxy, delegate, method, args, holder)) {
                return holder[0];
            }

            String dbName = safeNamespaceDb(delegate);
            String collName = safeNamespaceColl(delegate);
            CodecRegistry codecs = safeCodecRegistry(delegate);
            ClientSession session = extractSession(args);

            // Lazy iterables: capture full fluent chain before evaluating at terminal execution.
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
                Bson filter = extractFirstBson(args);
                Object result = invokeDelegate(delegate, method, args);
                if (result instanceof DistinctIterable<?> di) {
                    return wrapDistinctIterable(di, dbName, collName, filter, session, codecs, engine, analyzer);
                }
                return result;
            }
            if ("mapReduce".equals(name)) {
                MongoOperationInfo op = analyzer.analyzeSimpleOp(MongoOperationKind.MAP_REDUCE, dbName, collName);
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
                return SmartMongoClientProxy.wrap(nextColl, rawDatabase, engine);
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
                    // Fail closed on unknown WriteModel subtypes.
                    MongoOperationInfo op = analyzer.analyzeSimpleOp(MongoOperationKind.BULK_WRITE, dbName, collName);
                    engine.evaluate(op, session);
                }
            }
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

    private static final class FindIterableHandler<T> implements InvocationHandler {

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
        private Integer limit;
        private Integer skip;
        private boolean hasCollation;
        private boolean evaluated;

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
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("dbOptzUnwrap".equals(name) && method.getParameterCount() == 0) {
                return delegate;
            }
            Object[] holder = new Object[1];
            if (handleObjectMethod(proxy, delegate, method, args, holder)) {
                return holder[0];
            }

            // Capture fluent builder mutations
            if ("filter".equals(name) && args != null && args.length == 1 && args[0] instanceof Bson b) {
                this.filter = b;
            } else if ("projection".equals(name) && args != null && args.length == 1 && args[0] instanceof Bson b) {
                this.projection = b;
            } else if ("sort".equals(name) && args != null && args.length == 1 && args[0] instanceof Bson b) {
                this.sort = b;
            } else if ("limit".equals(name) && args != null && args.length == 1 && args[0] instanceof Integer i) {
                this.limit = i;
            } else if ("skip".equals(name) && args != null && args.length == 1 && args[0] instanceof Integer i) {
                this.skip = i;
            } else if ("collation".equals(name) && args != null && args.length == 1 && args[0] != null) {
                this.hasCollation = true;
            }

            if (TERMINAL_ITERABLE_METHODS.contains(name) && !evaluated) {
                evaluated = true;
                MongoOperationInfo op = analyzer.analyzeFilterOp(
                        MongoOperationKind.FIND, dbName, collName,
                        filter, projection, limit, skip, hasCollation, codecs);
                engine.evaluate(op, session);
                maybeSubmitFindExplain(op);
            }

            Object result = invokeDelegate(delegate, method, args);
            return result == delegate ? proxy : result;
        }

        private void maybeSubmitFindExplain(MongoOperationInfo op) {
            MongoAsyncExplainAnalyzer explain = engine.explainAnalyzer();
            if (explain == null || rawDatabase == null || session != null || collName.isEmpty()) {
                return;
            }
            try {
                BsonDocument cmd = new BsonDocument("find", new BsonString(collName));
                if (filter != null) {
                    cmd.append("filter", filter.toBsonDocument(BsonDocument.class, codecs));
                }
                if (sort != null) {
                    cmd.append("sort", sort.toBsonDocument(BsonDocument.class, codecs));
                }
                explain.submitIfEligible(rawDatabase, collName, cmd, op.shapeFingerprint());
            } catch (RuntimeException ignored) {
                // Async explain is strictly fail-open.
            }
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

    private static final class AggregateIterableHandler<T> implements InvocationHandler {

        private final AggregateIterable<T> delegate;
        private final MongoDatabase rawDatabase;
        private final String dbName;
        private final String collName;
        private final List<? extends Bson> pipeline;
        private final ClientSession session;
        private final CodecRegistry codecs;
        private final MongoRuleEngine engine;
        private final BsonAnalyzer analyzer;

        private boolean hasCollation;
        private boolean evaluated;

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
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("dbOptzUnwrap".equals(name) && method.getParameterCount() == 0) {
                return delegate;
            }
            Object[] holder = new Object[1];
            if (handleObjectMethod(proxy, delegate, method, args, holder)) {
                return holder[0];
            }
            if ("collation".equals(name) && args != null && args.length == 1 && args[0] != null) {
                this.hasCollation = true;
            }
            if (TERMINAL_ITERABLE_METHODS.contains(name) && !evaluated) {
                evaluated = true;
                MongoOperationInfo op = analyzer.analyzeAggregateOp(dbName, collName, pipeline, hasCollation, codecs);
                engine.evaluate(op, session);
                maybeSubmitAggregateExplain(op);
            }
            Object result = invokeDelegate(delegate, method, args);
            return result == delegate ? proxy : result;
        }

        private void maybeSubmitAggregateExplain(MongoOperationInfo op) {
            MongoAsyncExplainAnalyzer explain = engine.explainAnalyzer();
            if (explain == null || rawDatabase == null || session != null
                    || collName.isEmpty() || op.hasWritePipelineStage() || pipeline == null) {
                return;
            }
            try {
                BsonArray arr = new BsonArray();
                for (Bson stage : pipeline) {
                    if (stage != null) {
                        arr.add(stage.toBsonDocument(BsonDocument.class, codecs));
                    }
                }
                BsonDocument cmd = new BsonDocument("aggregate", new BsonString(collName))
                        .append("pipeline", arr)
                        .append("cursor", new BsonDocument());
                explain.submitIfEligible(rawDatabase, collName, cmd, op.shapeFingerprint());
            } catch (RuntimeException ignored) {
                // Async explain is strictly fail-open.
            }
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
            Bson initialFilter,
            ClientSession session,
            CodecRegistry codecs,
            MongoRuleEngine engine,
            BsonAnalyzer analyzer) {
        return (DistinctIterable<T>) Proxy.newProxyInstance(
                DistinctIterable.class.getClassLoader(),
                new Class<?>[] {DistinctIterable.class, DbOptzMongoProxy.class},
                new DistinctIterableHandler<>(delegate, dbName, collName, initialFilter, session, codecs, engine, analyzer));
    }

    private static final class DistinctIterableHandler<T> implements InvocationHandler {

        private final DistinctIterable<T> delegate;
        private final String dbName;
        private final String collName;
        private final ClientSession session;
        private final CodecRegistry codecs;
        private final MongoRuleEngine engine;
        private final BsonAnalyzer analyzer;

        private Bson filter;
        private boolean hasCollation;
        private boolean evaluated;

        DistinctIterableHandler(
                DistinctIterable<T> delegate,
                String dbName,
                String collName,
                Bson initialFilter,
                ClientSession session,
                CodecRegistry codecs,
                MongoRuleEngine engine,
                BsonAnalyzer analyzer) {
            this.delegate = delegate;
            this.dbName = dbName;
            this.collName = collName;
            this.filter = initialFilter;
            this.session = session;
            this.codecs = codecs;
            this.engine = engine;
            this.analyzer = analyzer;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("dbOptzUnwrap".equals(name) && method.getParameterCount() == 0) {
                return delegate;
            }
            Object[] holder = new Object[1];
            if (handleObjectMethod(proxy, delegate, method, args, holder)) {
                return holder[0];
            }
            if ("filter".equals(name) && args != null && args.length == 1 && args[0] instanceof Bson b) {
                this.filter = b;
            } else if ("collation".equals(name) && args != null && args.length == 1 && args[0] != null) {
                this.hasCollation = true;
            }
            if (TERMINAL_ITERABLE_METHODS.contains(name) && !evaluated) {
                evaluated = true;
                MongoOperationInfo op = analyzer.analyzeFilterOp(
                        MongoOperationKind.DISTINCT, dbName, collName, filter, null, null, null, hasCollation, codecs);
                engine.evaluate(op, session);
            }
            Object result = invokeDelegate(delegate, method, args);
            return result == delegate ? proxy : result;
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
