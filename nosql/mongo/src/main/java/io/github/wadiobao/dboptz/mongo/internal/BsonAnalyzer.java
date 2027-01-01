package io.github.wadiobao.dboptz.mongo.internal;

import com.mongodb.MongoClientSettings;
import io.github.wadiobao.dboptz.kernel.api.OptzTenantContext;
import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoLookupRef;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationKind;
import io.github.wadiobao.dboptz.mongo.api.MongoSortField;
import io.github.wadiobao.dboptz.mongo.api.MongoTenantMatchState;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonDocumentWrapper;
import org.bson.BsonRegularExpression;
import org.bson.BsonType;
import org.bson.BsonValue;
import org.bson.Document;
import org.bson.codecs.Codec;
import org.bson.codecs.configuration.CodecRegistry;
import org.bson.conversions.Bson;

/**
 * Bounded-depth, zero-literal BSON AST analyzer for MongoDB operations.
 *
 * @since 0.5.0
 */
public final class BsonAnalyzer {

    private static final Set<String> SERVER_JS_KEYS = Set.of("$where", "$function", "$accumulator");

    private static final Set<String> UPDATE_MUTATION_OPERATORS = Set.of(
            "$set", "$unset", "$rename", "$inc", "$mul", "$min", "$max",
            "$currentDate", "$bit", "$addToSet", "$pop", "$pull", "$push", "$pullAll");

    private static final Set<String> ADMIN_PIPELINE_STAGES = Set.of(
            "$currentOp", "$listSessions", "$listLocalSessions",
            "$collStats", "$indexStats", "$planCacheStats", "$listSampledQueries",
            "$changeStream", "$changeStreamSplitLargeEvent", "$listCatalog",
            "$queryStats", "$shardedDataDistribution", "$listSearchIndexes");

    /** Strictly liveness/session commands safe in BOTH Read-Only and AI Sandbox modes. */
    private static final Set<String> LIVENESS_SAFE_COMMANDS = Set.of(
            "ping", "hello", "ismaster", "endsessions", "refreshsessions",
            "committransaction", "aborttransaction", "getlasterror",
            "saslstart", "saslcontinue", "getmore", "killcursors");

    /** Read-only server metadata commands allowed in Read-Only mode, but blocked in AI Sandbox. */
    private static final Set<String> READ_ONLY_METADATA_COMMANDS = Set.of(
            "buildinfo", "serverstatus", "replsetgetstatus",
            "hostinfo", "whatsmyuri", "listcollections", "listdatabases");

    private static final Set<String> WRITE_COMMANDS = Set.of(
            "delete", "update", "insert", "findandmodify", "drop", "dropdatabase",
            "renamecollection", "clonecollectionascapped", "create", "createindexes",
            "dropindexes", "collmod", "mapreduce", "eval", "applyops", "shutdown", "compact", "bulkwrite");

    private final MongoConfig config;

    public BsonAnalyzer(MongoConfig config) {
        this.config = config == null ? MongoConfig.defaults() : config;
    }

    /** Analyzes a filter-based read or delete/count operation (convenience overload). */
    public MongoOperationInfo analyzeFilterOp(
            MongoOperationKind kind,
            String database,
            String collection,
            Bson filter,
            Bson projection,
            Integer limit,
            Integer skip,
            boolean hasCollation,
            CodecRegistry codecRegistry) {
        return analyzeFilterOp(kind, database, collection, filter, projection, null, limit, skip, hasCollation, false, codecRegistry);
    }

    /** Analyzes a filter-based read, delete, count, or {@code FindIterable.explain} operation (incl. {@code let} variables). */
    public MongoOperationInfo analyzeFilterOp(
            MongoOperationKind kind,
            String database,
            String collection,
            Bson filter,
            Bson projection,
            Bson letVars,
            Integer limit,
            Integer skip,
            boolean hasCollation,
            boolean executionExplain,
            CodecRegistry codecRegistry) {
        return analyzeFilterOp(
                kind, database, collection, filter, projection, null, letVars,
                limit, skip, hasCollation, executionExplain, codecRegistry);
    }

    /** Analyzes a filter-based read, delete, count, or {@code FindIterable.explain} operation (incl. {@code sort} and {@code let}). */
    public MongoOperationInfo analyzeFilterOp(
            MongoOperationKind kind,
            String database,
            String collection,
            Bson filter,
            Bson projection,
            Bson sort,
            Bson letVars,
            Integer limit,
            Integer skip,
            boolean hasCollation,
            boolean executionExplain,
            CodecRegistry codecRegistry) {
        CodecRegistry registry = effectiveRegistry(codecRegistry);
        String tenantField = config.tenant().tenantField();
        try {
            BsonDocument filterDoc = toBsonDoc(filter, registry);
            BsonDocument projDoc = toBsonDoc(projection, registry);
            BsonDocument sortDoc = toBsonDoc(sort, registry);
            BsonDocument letDoc = toBsonDoc(letVars, registry);
            String fp = BsonShapeFingerprinter.fingerprint(
                    kind, database, collection, filterDoc, projDoc,
                    config.maxBsonDepth(), config.maxBsonNodes());

            ScanState scan = new ScanState(config.maxBsonDepth(), config.maxBsonNodes(), hasCollation);
            if (filterDoc != null) {
                scanTree(filterDoc, 0, scan, true);
            }
            if (projDoc != null) {
                scanTree(projDoc, 0, scan, true);
            }
            if (sortDoc != null) {
                scanTree(sortDoc, 0, scan, true);
            }
            if (letDoc != null) {
                scanTree(letDoc, 0, scan, true);
            }

            boolean emptyFilter = isEffectivelyEmptyFilter(filterDoc, 0, scan);
            MongoTenantMatchState tenantFilterState = analyzeTenantFilter(filterDoc, tenantField, 0, scan);

            ProjectionInfo projInfo = extractProjection(projDoc);
            FilterEsrInfo esr = extractFilterEsr(filterDoc, 0, scan.maxDepth);
            List<MongoSortField> sortFields = extractSortFields(sortDoc);
            int optFlags = 0;
            if (!sortFields.isEmpty()) {
                optFlags |= MongoOperationInfo.FLAG_HAS_SORT;
            }
            if (esr.hasTextOrGeo) {
                optFlags |= MongoOperationInfo.FLAG_HAS_TEXT_OR_GEO;
            }
            if (projInfo.explicitIdInclude) {
                optFlags |= MongoOperationInfo.FLAG_EXPLICIT_ID_INCLUDE;
            }
            if (projInfo.explicitIdExclude) {
                optFlags |= MongoOperationInfo.FLAG_EXPLICIT_ID_EXCLUDE;
            }
            if (projInfo.hasComputedExpr) {
                optFlags |= MongoOperationInfo.FLAG_PROJECTION_HAS_COMPUTED_EXPR;
            }
            Set<String> refs = collection == null || collection.isEmpty() ? Set.of() : Set.of(collection);

            return new MongoOperationInfo(
                    kind, database, collection, fp, ParseStatus.OK, null,
                    emptyFilter,
                    scan.serverJsDetected, scan.serverJsReason,
                    scan.unanchoredRegexDetected, scan.unanchoredRegexReason,
                    limit, skip, hasCollation,
                    0, 0, false, false, false, false,
                    refs, Set.of(), Set.of(),
                    tenantFilterState, MongoTenantMatchState.NONE, false, false, false,
                    projInfo.explicit, projInfo.inclusion && !scan.referencesWholeRoot,
                    projInfo.included, projInfo.excluded, scan.referencedFields,
                    null, false, false, executionExplain,
                    optFlags, esr.equalityFields, esr.rangeFields, esr.negativeFields, sortFields, List.of());
        } catch (ComplexityExceededException e) {
            return failedOp(kind, database, collection, ParseStatus.TOO_COMPLEX, e.getMessage());
        } catch (RuntimeException e) {
            return failedOp(kind, database, collection, ParseStatus.FAILED, "BSON analysis failed");
        }
    }

    /** Analyzes a {@code distinct(fieldName, filter)} operation, recording {@code fieldName} for denied-field enforcement. */
    public MongoOperationInfo analyzeDistinctOp(
            String database,
            String collection,
            String fieldName,
            Bson filter,
            boolean hasCollation,
            CodecRegistry codecRegistry) {
        CodecRegistry registry = effectiveRegistry(codecRegistry);
        String tenantField = config.tenant().tenantField();
        try {
            BsonDocument filterDoc = toBsonDoc(filter, registry);
            String fp = BsonShapeFingerprinter.fingerprint(
                    MongoOperationKind.DISTINCT, database, collection, filterDoc,
                    fieldName == null ? null : new Document("distinct", fieldName),
                    config.maxBsonDepth(), config.maxBsonNodes());

            ScanState scan = new ScanState(config.maxBsonDepth(), config.maxBsonNodes(), hasCollation);
            if (filterDoc != null) {
                scanTree(filterDoc, 0, scan, true);
            }
            Set<String> projected = new LinkedHashSet<>();
            if (fieldName != null && !fieldName.isBlank()) {
                scan.referencedFields.add(fieldName);
                projected.add(fieldName);
            }

            boolean emptyFilter = isEffectivelyEmptyFilter(filterDoc, 0, scan);
            MongoTenantMatchState tenantFilterState = analyzeTenantFilter(filterDoc, tenantField, 0, scan);
            Set<String> refs = collection == null || collection.isEmpty() ? Set.of() : Set.of(collection);

            return new MongoOperationInfo(
                    MongoOperationKind.DISTINCT, database, collection, fp, ParseStatus.OK, null,
                    emptyFilter,
                    scan.serverJsDetected, scan.serverJsReason,
                    scan.unanchoredRegexDetected, scan.unanchoredRegexReason,
                    null, null, hasCollation,
                    0, 0, false, false, false, false,
                    refs, Set.of(), Set.of(),
                    tenantFilterState, MongoTenantMatchState.NONE, false, false, false,
                    !projected.isEmpty(), !projected.isEmpty(), projected, Set.of(), scan.referencedFields,
                    null, false, false, false);
        } catch (ComplexityExceededException e) {
            return failedOp(MongoOperationKind.DISTINCT, database, collection, ParseStatus.TOO_COMPLEX, e.getMessage());
        } catch (RuntimeException e) {
            return failedOp(MongoOperationKind.DISTINCT, database, collection, ParseStatus.FAILED, "BSON distinct analysis failed");
        }
    }

    /** Analyzes a Change Stream {@code watch(pipeline)} call on client, database, or collection. */
    public MongoOperationInfo analyzeWatchOp(
            String database,
            String collection,
            List<? extends Bson> pipeline,
            CodecRegistry codecRegistry) {
        CodecRegistry registry = effectiveRegistry(codecRegistry);
        try {
            List<BsonDocument> stages = toBsonDocList(pipeline, registry);
            String fp = BsonShapeFingerprinter.fingerprint(
                    MongoOperationKind.WATCH, database, collection, stages, null,
                    config.maxBsonDepth(), config.maxBsonNodes());
            ScanState scan = new ScanState(config.maxBsonDepth(), config.maxBsonNodes(), false);
            for (BsonDocument stage : stages) {
                scanTree(stage, 0, scan, true);
            }
            Set<String> refs = collection == null || collection.isEmpty() ? Set.of() : Set.of(collection);
            return new MongoOperationInfo(
                    MongoOperationKind.WATCH, database, collection, fp, ParseStatus.OK, null,
                    false,
                    scan.serverJsDetected, scan.serverJsReason,
                    scan.unanchoredRegexDetected, scan.unanchoredRegexReason,
                    null, null, false,
                    stages.size(), 0, false, false, false, false,
                    refs, Set.of(), Set.of(),
                    MongoTenantMatchState.NONE, MongoTenantMatchState.NONE, false, false, false,
                    false, false, Set.of(), Set.of(), scan.referencedFields,
                    null, false, false, false);
        } catch (ComplexityExceededException e) {
            return failedOp(MongoOperationKind.WATCH, database, collection, ParseStatus.TOO_COMPLEX, e.getMessage());
        } catch (RuntimeException e) {
            return failedOp(MongoOperationKind.WATCH, database, collection, ParseStatus.FAILED, "BSON watch analysis failed");
        }
    }

    /** Analyzes a DDL / schema / index / view / rename operation. */
    public MongoOperationInfo analyzeDdlOp(
            String database,
            String collection,
            Set<String> extraReferencedCollections,
            Set<String> writeTargets,
            boolean destructiveEmptyFilter,
            List<? extends Bson> optionalPipeline,
            CodecRegistry codecRegistry) {
        CodecRegistry registry = effectiveRegistry(codecRegistry);
        try {
            List<BsonDocument> stages = toBsonDocList(optionalPipeline, registry);
            String fp = BsonShapeFingerprinter.fingerprint(
                    MongoOperationKind.DDL_WRITE, database, collection, stages, null,
                    config.maxBsonDepth(), config.maxBsonNodes());
            ScanState scan = new ScanState(config.maxBsonDepth(), config.maxBsonNodes(), false);
            for (BsonDocument stage : stages) {
                scanTree(stage, 0, scan, true);
            }
            Set<String> refs = new LinkedHashSet<>();
            if (collection != null && !collection.isEmpty()) {
                refs.add(collection);
            }
            if (extraReferencedCollections != null) {
                for (String c : extraReferencedCollections) {
                    if (c != null && !c.isEmpty()) {
                        refs.add(c);
                    }
                }
            }
            Set<String> targets = writeTargets == null ? Set.of() : writeTargets;
            return new MongoOperationInfo(
                    MongoOperationKind.DDL_WRITE, database, collection, fp, ParseStatus.OK, null,
                    destructiveEmptyFilter,
                    scan.serverJsDetected, scan.serverJsReason,
                    scan.unanchoredRegexDetected, scan.unanchoredRegexReason,
                    null, null, false,
                    stages.size(), 0, false, false, false, false,
                    refs, Set.of(), targets,
                    MongoTenantMatchState.NONE, MongoTenantMatchState.NONE, false, false, false,
                    false, false, Set.of(), Set.of(), scan.referencedFields,
                    null, true, false, false);
        } catch (ComplexityExceededException e) {
            return failedOp(MongoOperationKind.DDL_WRITE, database, collection, ParseStatus.TOO_COMPLEX, e.getMessage());
        } catch (RuntimeException e) {
            return failedOp(MongoOperationKind.DDL_WRITE, database, collection, ParseStatus.FAILED, "DDL analysis failed");
        }
    }

    /** Analyzes an {@code updateOne}/{@code updateMany}/{@code findOneAndUpdate} operation. */
    public MongoOperationInfo analyzeUpdateOp(
            MongoOperationKind kind,
            String database,
            String collection,
            Bson filter,
            Bson updateDocBson,
            List<? extends Bson> updatePipeline,
            List<? extends Bson> arrayFilters,
            boolean upsert,
            boolean hasCollation,
            CodecRegistry codecRegistry) {
        CodecRegistry registry = effectiveRegistry(codecRegistry);
        String tenantField = config.tenant().tenantField();
        try {
            BsonDocument filterDoc = toBsonDoc(filter, registry);
            BsonDocument updateDoc = toBsonDoc(updateDocBson, registry);
            List<BsonDocument> pipelineDocs = toBsonDocList(updatePipeline, registry);
            List<BsonDocument> arrayFilterDocs = toBsonDocList(arrayFilters, registry);

            Object secondary = updateDoc != null ? updateDoc : pipelineDocs;
            String fp = BsonShapeFingerprinter.fingerprint(
                    kind, database, collection, filterDoc, secondary,
                    config.maxBsonDepth(), config.maxBsonNodes());

            ScanState scan = new ScanState(config.maxBsonDepth(), config.maxBsonNodes(), hasCollation);
            if (filterDoc != null) {
                scanTree(filterDoc, 0, scan, false);
            }
            if (updateDoc != null) {
                scanTree(updateDoc, 0, scan, false);
            }
            for (BsonDocument stage : pipelineDocs) {
                scanTree(stage, 0, scan, false);
            }
            for (BsonDocument af : arrayFilterDocs) {
                scanTree(af, 0, scan, false);
            }

            boolean emptyFilter = isEffectivelyEmptyFilter(filterDoc, 0, scan);
            MongoTenantMatchState tenantFilterState = analyzeTenantFilter(filterDoc, tenantField, 0, scan);
            UpdateTamperResult tamper = analyzeUpdateTenantTampering(updateDoc, pipelineDocs, tenantField, upsert);

            Set<String> refs = collection == null || collection.isEmpty() ? Set.of() : Set.of(collection);
            return new MongoOperationInfo(
                    kind, database, collection, fp, ParseStatus.OK, null,
                    emptyFilter,
                    scan.serverJsDetected, scan.serverJsReason,
                    scan.unanchoredRegexDetected, scan.unanchoredRegexReason,
                    null, null, hasCollation,
                    pipelineDocs.size(), 0, false, false, false, false,
                    refs, Set.of(), Set.of(),
                    tenantFilterState, MongoTenantMatchState.NONE, tamper.tampered, upsert, tamper.upsertSetsVerifiedTenant,
                    false, false, Set.of(), Set.of(), Set.of(),
                    null, false, false, false);
        } catch (ComplexityExceededException e) {
            return failedOp(kind, database, collection, ParseStatus.TOO_COMPLEX, e.getMessage());
        } catch (RuntimeException e) {
            return failedOp(kind, database, collection, ParseStatus.FAILED, "BSON update analysis failed");
        }
    }

    /** Analyzes a {@code replaceOne}/{@code findOneAndReplace} operation. */
    public MongoOperationInfo analyzeReplaceOp(
            MongoOperationKind kind,
            String database,
            String collection,
            Bson filter,
            Object replacement,
            boolean upsert,
            boolean hasCollation,
            CodecRegistry codecRegistry) {
        CodecRegistry registry = effectiveRegistry(codecRegistry);
        String tenantField = config.tenant().tenantField();
        try {
            BsonDocument filterDoc = toBsonDoc(filter, registry);
            BsonDocument replDoc = toDocumentForInspection(replacement, registry);
            String fp = BsonShapeFingerprinter.fingerprint(
                    kind, database, collection, filterDoc, replDoc,
                    config.maxBsonDepth(), config.maxBsonNodes());

            ScanState scan = new ScanState(config.maxBsonDepth(), config.maxBsonNodes(), hasCollation);
            if (filterDoc != null) {
                scanTree(filterDoc, 0, scan, false);
            }
            if (replDoc != null) {
                scanTree(replDoc, 0, scan, false);
            }

            boolean emptyFilter = isEffectivelyEmptyFilter(filterDoc, 0, scan);
            MongoTenantMatchState tenantFilterState = analyzeTenantFilter(filterDoc, tenantField, 0, scan);
            MongoTenantMatchState tenantInsertState = replDoc == null
                    ? MongoTenantMatchState.UNVERIFIABLE
                    : analyzeInsertedDocTenant(replDoc, tenantField);
            boolean tampered = tenantInsertState == MongoTenantMatchState.NONE
                    || tenantInsertState == MongoTenantMatchState.MISMATCHED
                    || tenantInsertState == MongoTenantMatchState.UNVERIFIABLE;

            Set<String> refs = collection == null || collection.isEmpty() ? Set.of() : Set.of(collection);
            return new MongoOperationInfo(
                    kind, database, collection, fp, ParseStatus.OK, null,
                    emptyFilter,
                    scan.serverJsDetected, scan.serverJsReason,
                    scan.unanchoredRegexDetected, scan.unanchoredRegexReason,
                    null, null, hasCollation,
                    0, 0, false, false, false, false,
                    refs, Set.of(), Set.of(),
                    tenantFilterState, tenantInsertState, tampered, upsert, !tampered,
                    false, false, Set.of(), Set.of(), Set.of(),
                    null, false, false, false);
        } catch (ComplexityExceededException e) {
            return failedOp(kind, database, collection, ParseStatus.TOO_COMPLEX, e.getMessage());
        } catch (RuntimeException e) {
            return failedOp(kind, database, collection, ParseStatus.FAILED, "BSON replace analysis failed");
        }
    }

    /** Analyzes an {@code insertOne} or {@code insertMany} operation across all inserted documents. */
    public MongoOperationInfo analyzeInsertOp(
            MongoOperationKind kind,
            String database,
            String collection,
            List<?> documents,
            CodecRegistry codecRegistry) {
        CodecRegistry registry = effectiveRegistry(codecRegistry);
        String tenantField = config.tenant().tenantField();
        try {
            List<BsonDocument> inspected = new ArrayList<>();
            MongoTenantMatchState aggregateTenant = MongoTenantMatchState.NONE;
            boolean first = true;
            ScanState scan = new ScanState(config.maxBsonDepth(), config.maxBsonNodes(), false);
            if (documents != null) {
                for (Object docObj : documents) {
                    BsonDocument bdoc = toDocumentForInspection(docObj, registry);
                    if (inspected.isEmpty() && bdoc != null) {
                        inspected.add(bdoc);
                    }
                    if (bdoc != null) {
                        scanTree(bdoc, 0, scan, false);
                    }
                    MongoTenantMatchState docState = bdoc == null
                            ? MongoTenantMatchState.UNVERIFIABLE
                            : analyzeInsertedDocTenant(bdoc, tenantField);
                    if (first) {
                        aggregateTenant = docState;
                        first = false;
                    } else {
                        aggregateTenant = combineInsertStates(aggregateTenant, docState);
                    }
                }
            }
            String fp = BsonShapeFingerprinter.fingerprint(
                    kind, database, collection, inspected.isEmpty() ? null : inspected.get(0), null,
                    config.maxBsonDepth(), config.maxBsonNodes());
            Set<String> refs = collection == null || collection.isEmpty() ? Set.of() : Set.of(collection);
            return new MongoOperationInfo(
                    kind, database, collection, fp, ParseStatus.OK, null,
                    false,
                    scan.serverJsDetected, scan.serverJsReason,
                    scan.unanchoredRegexDetected, scan.unanchoredRegexReason,
                    null, null, false,
                    0, 0, false, false, false, false,
                    refs, Set.of(), Set.of(),
                    MongoTenantMatchState.NONE, aggregateTenant, false, false, false,
                    false, false, Set.of(), Set.of(), Set.of(),
                    null, false, false, false);
        } catch (ComplexityExceededException e) {
            return failedOp(kind, database, collection, ParseStatus.TOO_COMPLEX, e.getMessage());
        } catch (RuntimeException e) {
            return failedOp(kind, database, collection, ParseStatus.FAILED, "BSON insert analysis failed");
        }
    }

    /** Analyzes an aggregation pipeline (convenience overload). */
    public MongoOperationInfo analyzeAggregateOp(
            String database,
            String collection,
            List<? extends Bson> pipeline,
            boolean hasCollation,
            CodecRegistry codecRegistry) {
        return analyzeAggregateOp(database, collection, pipeline, null, hasCollation, false, codecRegistry);
    }

    /** Analyzes an aggregation pipeline ({@code collection.aggregate}, {@code db.aggregate}, or {@code AggregateIterable.explain}) incl. {@code let} variables. */
    public MongoOperationInfo analyzeAggregateOp(
            String database,
            String collection,
            List<? extends Bson> pipeline,
            Bson letVars,
            boolean hasCollation,
            boolean executionExplain,
            CodecRegistry codecRegistry) {
        CodecRegistry registry = effectiveRegistry(codecRegistry);
        String tenantField = config.tenant().tenantField();
        try {
            List<BsonDocument> stages = toBsonDocList(pipeline, registry);
            BsonDocument letDoc = toBsonDoc(letVars, registry);
            String fp = BsonShapeFingerprinter.fingerprint(
                    MongoOperationKind.AGGREGATE, database, collection, stages, letDoc,
                    config.maxBsonDepth(), config.maxBsonNodes());

            ScanState scan = new ScanState(config.maxBsonDepth(), config.maxBsonNodes(), hasCollation);
            for (BsonDocument stage : stages) {
                scanTree(stage, 0, scan, true);
            }
            if (letDoc != null) {
                scanTree(letDoc, 0, scan, true);
            }

            PipelineSummary summary = new PipelineSummary();
            if (collection != null && !collection.isEmpty()) {
                summary.referencedCollections.add(collection);
            }
            inspectPipeline(stages, tenantField, summary, 0, scan);

            return new MongoOperationInfo(
                    MongoOperationKind.AGGREGATE, database, collection, fp, ParseStatus.OK, null,
                    false,
                    scan.serverJsDetected, scan.serverJsReason,
                    scan.unanchoredRegexDetected, scan.unanchoredRegexReason,
                    summary.limit, summary.skip, hasCollation,
                    summary.totalStageCount, summary.lookupCount,
                    summary.hasWriteStage, summary.hasOutStage, summary.hasAdminStage, summary.hasDocumentsStage,
                    summary.referencedCollections, summary.unscopedReferencedCollections, summary.writeTargetCollections,
                    summary.leadingTenantState, MongoTenantMatchState.NONE, false, false, false,
                    summary.hasExplicitProjection, summary.finalInclusionProjection && !scan.referencesWholeRoot,
                    summary.projectedFields, summary.excludedFields, scan.referencedFields,
                    null, false, false, executionExplain,
                    summary.optimizerFlags,
                    summary.equalityFilterFields,
                    summary.rangeFilterFields,
                    summary.negativeFilterFields,
                    summary.sortFields,
                    summary.lookupRefs);
        } catch (ComplexityExceededException e) {
            return failedOp(MongoOperationKind.AGGREGATE, database, collection, ParseStatus.TOO_COMPLEX, e.getMessage());
        } catch (RuntimeException e) {
            return failedOp(MongoOperationKind.AGGREGATE, database, collection, ParseStatus.FAILED, "BSON aggregate analysis failed");
        }
    }

    /** Analyzes a simple collection/database operation with no filter payload. */
    public MongoOperationInfo analyzeSimpleOp(
            MongoOperationKind kind,
            String database,
            String collection) {
        String fp = BsonShapeFingerprinter.fingerprint(
                kind, database, collection, null, null, config.maxBsonDepth(), config.maxBsonNodes());
        boolean emptyFilter = kind == MongoOperationKind.DROP_COLLECTION || kind == MongoOperationKind.DROP_DATABASE;
        boolean serverJs = kind == MongoOperationKind.MAP_REDUCE;
        Set<String> refs = collection == null || collection.isEmpty() ? Set.of() : Set.of(collection);
        return new MongoOperationInfo(
                kind, database, collection, fp, ParseStatus.OK, null,
                emptyFilter,
                serverJs, serverJs ? "mapReduce executes server-side JavaScript" : null,
                false, null,
                null, null, false,
                0, 0, false, false, false, false,
                refs, Set.of(), Set.of(),
                MongoTenantMatchState.NONE, MongoTenantMatchState.NONE, false, false, false,
                false, false, Set.of(), Set.of(), Set.of(),
                null, false, false, false);
    }

    /** Analyzes a raw {@code database.runCommand(Bson)} command document. */
    public MongoOperationInfo analyzeRunCommand(
            String database,
            Bson command,
            CodecRegistry codecRegistry) {
        CodecRegistry registry = effectiveRegistry(codecRegistry);
        String tenantField = config.tenant().tenantField();
        try {
            BsonDocument cmd = toBsonDoc(command, registry);
            String fp = BsonShapeFingerprinter.fingerprint(
                    MongoOperationKind.RUN_COMMAND, database, "", cmd, null,
                    config.maxBsonDepth(), config.maxBsonNodes());
            if (cmd == null || cmd.isEmpty()) {
                return failedOp(MongoOperationKind.RUN_COMMAND, database, "", ParseStatus.FAILED, "empty runCommand");
            }
            ScanState scan = new ScanState(config.maxBsonDepth(), config.maxBsonNodes(), false);
            scanTree(cmd, 0, scan, true);

            String rawName = cmd.getFirstKey();
            String lower = rawName == null ? "" : rawName.toLowerCase(Locale.ROOT);
            boolean infraSafe = LIVENESS_SAFE_COMMANDS.contains(lower);
            boolean readOnlyMeta = READ_ONLY_METADATA_COMMANDS.contains(lower);
            boolean isWrite = WRITE_COMMANDS.contains(lower);
            String targetColl = "";
            BsonValue firstVal = cmd.get(rawName);
            if (firstVal != null && firstVal.isString()) {
                targetColl = firstVal.asString().getValue();
            }

            boolean emptyFilter = false;
            boolean serverJs = scan.serverJsDetected || "eval".equals(lower) || "mapreduce".equals(lower);
            String serverJsReason = scan.serverJsReason != null
                    ? scan.serverJsReason
                    : ("eval".equals(lower) || "mapreduce".equals(lower)
                            ? "runCommand(" + rawName + ") executes server-side JavaScript"
                            : null);
            boolean executionExplain = false;
            boolean hasWriteStage = false;
            boolean hasOutStage = false;
            boolean hasAdminStage = false;
            boolean hasDocumentsStage = false;
            Integer cmdLimit = null;
            Integer cmdSkip = null;
            ProjectionInfo cmdProj = new ProjectionInfo(false, false, Set.of(), Set.of());
            MongoTenantMatchState tenantFilterState = MongoTenantMatchState.NONE;
            MongoTenantMatchState tenantInsertState = MongoTenantMatchState.NONE;
            boolean tenantTampered = false;
            boolean upsert = false;
            boolean upsertSetsVerifiedTenant = true;
            Set<String> refs = new LinkedHashSet<>();
            Set<String> unscopedRefs = new LinkedHashSet<>();
            Set<String> writeTargets = new LinkedHashSet<>();
            if (!targetColl.isEmpty()) {
                refs.add(targetColl);
            }

            if ("drop".equals(lower) || "dropdatabase".equals(lower)) {
                emptyFilter = true;
                if (!targetColl.isEmpty()) {
                    writeTargets.add(targetColl);
                }
            } else if ("renamecollection".equals(lower)) {
                emptyFilter = true;
                String src = stripDbPrefix(targetColl);
                String dst = stripDbPrefix(getStringOrNull(cmd, "to"));
                targetColl = src;
                refs.clear();
                if (!src.isEmpty()) {
                    refs.add(src);
                    writeTargets.add(src);
                }
                if (!dst.isEmpty()) {
                    refs.add(dst);
                    writeTargets.add(dst);
                }
            } else if ("bulkwrite".equals(lower)) {
                isWrite = true;
                emptyFilter = true;
            } else if ("delete".equals(lower)) {
                BsonArray deletes = getArrayOrNull(cmd, "deletes");
                if (deletes == null || deletes.isEmpty()) {
                    emptyFilter = true;
                } else {
                    boolean first = true;
                    for (BsonValue item : deletes) {
                        MongoTenantMatchState entryState;
                        if (item.isDocument()) {
                            BsonDocument q = getDocOrNull(item.asDocument(), "q");
                            if (isEffectivelyEmptyFilter(q, 0, scan)) {
                                emptyFilter = true;
                            }
                            entryState = analyzeTenantFilter(q, tenantField, 0, scan);
                        } else {
                            emptyFilter = true;
                            entryState = MongoTenantMatchState.UNVERIFIABLE;
                        }
                        tenantFilterState = first ? entryState : combineBatchFilterStates(tenantFilterState, entryState);
                        first = false;
                    }
                }
            } else if ("update".equals(lower)) {
                BsonArray updates = getArrayOrNull(cmd, "updates");
                if (updates == null || updates.isEmpty()) {
                    emptyFilter = true;
                } else {
                    boolean first = true;
                    for (BsonValue item : updates) {
                        MongoTenantMatchState entryState;
                        if (item.isDocument()) {
                            BsonDocument updItem = item.asDocument();
                            BsonDocument q = getDocOrNull(updItem, "q");
                            if (isEffectivelyEmptyFilter(q, 0, scan)) {
                                emptyFilter = true;
                            }
                            entryState = analyzeTenantFilter(q, tenantField, 0, scan);
                            boolean itemUpsert = updItem.containsKey("upsert") && updItem.get("upsert").isBoolean()
                                    && updItem.getBoolean("upsert").getValue();
                            upsert |= itemUpsert;
                            BsonValue u = updItem.get("u");
                            UpdateTamperResult r = UpdateTamperResult.CLEAN;
                            if (u != null && u.isDocument()) {
                                r = analyzeUpdateTenantTampering(u.asDocument(), List.of(), tenantField, itemUpsert);
                            } else if (u != null && u.isArray()) {
                                r = analyzeUpdateTenantTampering(null, extractDocList(u.asArray()), tenantField, itemUpsert);
                            }
                            tenantTampered |= r.tampered;
                            if (itemUpsert && !r.upsertSetsVerifiedTenant) {
                                upsertSetsVerifiedTenant = false;
                            }
                        } else {
                            emptyFilter = true;
                            entryState = MongoTenantMatchState.UNVERIFIABLE;
                        }
                        tenantFilterState = first ? entryState : combineBatchFilterStates(tenantFilterState, entryState);
                        first = false;
                    }
                }
            } else if ("insert".equals(lower)) {
                BsonArray docs = getArrayOrNull(cmd, "documents");
                if (docs != null && !docs.isEmpty()) {
                    boolean first = true;
                    for (BsonValue item : docs) {
                        MongoTenantMatchState s = item.isDocument()
                                ? analyzeInsertedDocTenant(item.asDocument(), tenantField)
                                : MongoTenantMatchState.UNVERIFIABLE;
                        tenantInsertState = first ? s : combineInsertStates(tenantInsertState, s);
                        first = false;
                    }
                }
            } else if ("findandmodify".equals(lower)) {
                BsonDocument q = getDocOrNull(cmd, "query");
                if (isEffectivelyEmptyFilter(q, 0, scan)) {
                    emptyFilter = true;
                }
                tenantFilterState = analyzeTenantFilter(q, tenantField, 0, scan);
                BsonValue u = cmd.get("update");
                upsert = cmd.containsKey("upsert") && cmd.get("upsert").isBoolean()
                        && cmd.getBoolean("upsert").getValue();
                UpdateTamperResult r = UpdateTamperResult.CLEAN;
                if (u != null && u.isDocument()) {
                    r = analyzeUpdateTenantTampering(u.asDocument(), List.of(), tenantField, upsert);
                } else if (u != null && u.isArray()) {
                    r = analyzeUpdateTenantTampering(null, extractDocList(u.asArray()), tenantField, upsert);
                }
                tenantTampered |= r.tampered;
                upsertSetsVerifiedTenant = r.upsertSetsVerifiedTenant;
            } else if ("find".equals(lower) || "count".equals(lower) || "distinct".equals(lower)) {
                BsonDocument q = getDocOrNull(cmd, "filter");
                if (q == null) {
                    q = getDocOrNull(cmd, "query");
                }
                emptyFilter = isEffectivelyEmptyFilter(q, 0, scan);
                tenantFilterState = analyzeTenantFilter(q, tenantField, 0, scan);
                if ("find".equals(lower)) {
                    BsonValue limVal = cmd.get("limit");
                    if (limVal != null && limVal.isNumber()) {
                        long rawLim = limVal.asNumber().longValue();
                        cmdLimit = rawLim > Integer.MAX_VALUE ? Integer.MAX_VALUE : (rawLim < 0 ? 0 : (int) rawLim);
                    }
                    BsonValue skipVal = cmd.get("skip");
                    if (skipVal != null && skipVal.isNumber()) {
                        long rawSkip = skipVal.asNumber().longValue();
                        cmdSkip = rawSkip > Integer.MAX_VALUE ? Integer.MAX_VALUE : (rawSkip < 0 ? 0 : (int) rawSkip);
                    }
                    BsonDocument projDoc = getDocOrNull(cmd, "projection");
                    if (projDoc != null) {
                        cmdProj = extractProjection(projDoc);
                    }
                }
            } else if ("aggregate".equals(lower)) {
                BsonArray pipeArr = getArrayOrNull(cmd, "pipeline");
                if (pipeArr != null) {
                    PipelineSummary ps = new PipelineSummary();
                    if (!targetColl.isEmpty()) {
                        ps.referencedCollections.add(targetColl);
                    }
                    inspectPipeline(extractDocList(pipeArr), tenantField, ps, 0, scan);
                    hasWriteStage = ps.hasWriteStage;
                    hasOutStage = ps.hasOutStage;
                    hasAdminStage = ps.hasAdminStage;
                    hasDocumentsStage = ps.hasDocumentsStage;
                    tenantFilterState = ps.leadingTenantState;
                    refs.addAll(ps.referencedCollections);
                    unscopedRefs.addAll(ps.unscopedReferencedCollections);
                    writeTargets.addAll(ps.writeTargetCollections);
                    isWrite |= ps.hasWriteStage;
                }
            } else if ("explain".equals(lower)) {
                // Omitted verbosity defaults to allPlansExecution in MongoDB!
                BsonValue verb = cmd.get("verbosity");
                String v = (verb != null && verb.isString()) ? verb.asString().getValue() : null;
                if (v == null || !"queryPlanner".equalsIgnoreCase(v)) {
                    executionExplain = true;
                }
                BsonDocument inner = getDocOrNull(cmd, rawName);
                if (inner != null && !inner.isEmpty()) {
                    MongoOperationInfo innerOp = analyzeRunCommand(database, inner, registry);
                    targetColl = innerOp.collection();
                    refs.addAll(innerOp.referencedCollections());
                    unscopedRefs.addAll(innerOp.unscopedReferencedCollections());
                    writeTargets.addAll(innerOp.writeTargetCollections());
                    tenantFilterState = innerOp.tenantFilterState();
                    serverJs |= innerOp.serverJsDetected();
                    if (serverJsReason == null) {
                        serverJsReason = innerOp.serverJsReason();
                    }
                }
            } else if (!infraSafe && !readOnlyMeta) {
                isWrite = true;
            }

            return new MongoOperationInfo(
                    MongoOperationKind.RUN_COMMAND, database, targetColl, fp, ParseStatus.OK, null,
                    emptyFilter,
                    serverJs, serverJsReason,
                    scan.unanchoredRegexDetected, scan.unanchoredRegexReason,
                    cmdLimit, cmdSkip, false,
                    0, 0, hasWriteStage, hasOutStage, hasAdminStage, hasDocumentsStage,
                    refs, unscopedRefs, writeTargets,
                    tenantFilterState, tenantInsertState, tenantTampered, upsert, upsertSetsVerifiedTenant,
                    cmdProj.explicit, cmdProj.inclusion && !scan.referencesWholeRoot,
                    cmdProj.included, cmdProj.excluded, scan.referencedFields,
                    rawName, isWrite, infraSafe, executionExplain);
        } catch (ComplexityExceededException e) {
            return failedOp(MongoOperationKind.RUN_COMMAND, database, "", ParseStatus.TOO_COMPLEX, e.getMessage());
        } catch (RuntimeException e) {
            return failedOp(MongoOperationKind.RUN_COMMAND, database, "", ParseStatus.FAILED, "runCommand analysis failed");
        }
    }

    private static String stripDbPrefix(String ns) {
        if (ns == null || ns.isBlank()) {
            return "";
        }
        int dot = ns.indexOf('.');
        return (dot > 0 && dot < ns.length() - 1) ? ns.substring(dot + 1) : ns;
    }

    // -------------------------------------------------------------------------
    // Empty & Tautological Filter Detection (supports multi-key tautology conjunctions)
    // -------------------------------------------------------------------------

    boolean isEffectivelyEmptyFilter(BsonDocument filter, int depth, ScanState scan) {
        if (filter == null || filter.isEmpty()) {
            return true;
        }
        if (depth > scan.maxDepth || !scan.consume()) {
            throw new ComplexityExceededException("BSON filter nesting depth/node budget exceeded");
        }
        if (filter.containsKey("$query") && filter.get("$query").isDocument()) {
            return isEffectivelyEmptyFilter(filter.getDocument("$query"), depth + 1, scan);
        }
        int meaningfulKeys = 0;
        for (Map.Entry<String, BsonValue> entry : filter.entrySet()) {
            String key = entry.getKey();
            if ("$comment".equals(key)) {
                continue;
            }
            meaningfulKeys++;
            if (!isTautologicalEntry(key, entry.getValue(), depth + 1, scan)) {
                return false;
            }
        }
        // True if 0 meaningful keys OR every meaningful top-level entry is tautological!
        return meaningfulKeys >= 0;
    }

    private boolean isTautologicalEntry(String key, BsonValue val, int depth, ScanState scan) {
        if (val == null) {
            return false;
        }
        if ("$and".equals(key) && val.isArray()) {
            BsonArray arr = val.asArray();
            if (arr.isEmpty()) {
                return true;
            }
            for (BsonValue item : arr) {
                if (!item.isDocument() || !isEffectivelyEmptyFilter(item.asDocument(), depth + 1, scan)) {
                    return false;
                }
            }
            return true;
        }
        if ("$nor".equals(key) && val.isArray()) {
            BsonArray arr = val.asArray();
            if (arr.isEmpty()) {
                return true;
            }
            for (BsonValue item : arr) {
                if (!item.isDocument() || !isAlwaysFalseFilter(item.asDocument())) {
                    return false;
                }
            }
            return true;
        }
        if ("$or".equals(key) && val.isArray()) {
            BsonArray arr = val.asArray();
            if (arr.isEmpty()) {
                return true;
            }
            for (BsonValue item : arr) {
                if (item.isDocument() && isEffectivelyEmptyFilter(item.asDocument(), depth + 1, scan)) {
                    return true;
                }
            }
            return false;
        }
        if ("$jsonSchema".equals(key) && val.isDocument()) {
            BsonDocument schema = val.asDocument();
            if (schema.isEmpty()) {
                return true;
            }
            return schema.size() == 1 && schema.containsKey("bsonType")
                    && schema.get("bsonType").isString()
                    && "object".equals(schema.getString("bsonType").getValue());
        }
        if ("$expr".equals(key)) {
            return isConstantTrueExpr(val, depth + 1, scan);
        }
        if (val.isDocument()) {
            BsonDocument ops = val.asDocument();
            if (ops.size() == 1) {
                if (ops.containsKey("$nin") && ops.get("$nin").isArray() && ops.getArray("$nin").isEmpty()) {
                    return true;
                }
                if ("_id".equals(key)) {
                    if (ops.containsKey("$ne") && ops.get("$ne").isNull()) {
                        return true;
                    }
                    if (ops.containsKey("$exists") && ops.get("$exists").isBoolean()
                            && ops.getBoolean("$exists").getValue()) {
                        return true;
                    }
                    if (ops.containsKey("$not") && ops.get("$not").isDocument()) {
                        BsonDocument inner = ops.getDocument("$not");
                        if (inner.size() == 1 && inner.containsKey("$eq") && inner.get("$eq").isNull()) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static boolean isAlwaysFalseFilter(BsonDocument doc) {
        if (doc.size() == 1 && doc.containsKey("_id") && doc.get("_id").isDocument()) {
            BsonDocument idPred = doc.getDocument("_id");
            return idPred.size() == 1 && idPred.containsKey("$exists")
                    && idPred.get("$exists").isBoolean()
                    && !idPred.getBoolean("$exists").getValue();
        }
        return false;
    }

    private boolean isConstantTrueExpr(BsonValue expr, int depth, ScanState scan) {
        if (expr == null) {
            return false;
        }
        if (depth > scan.maxDepth || !scan.consume()) {
            throw new ComplexityExceededException("BSON $expr budget exceeded");
        }
        if (expr.isBoolean()) {
            return expr.asBoolean().getValue();
        }
        if (expr.isInt32()) {
            return expr.asInt32().getValue() != 0;
        }
        if (expr.isInt64()) {
            return expr.asInt64().getValue() != 0L;
        }
        if (expr.isString()) {
            String s = expr.asString().getValue();
            // Non-field string literals are truthy in MongoDB $expr!
            return !s.startsWith("$");
        }
        if (expr.isArray()) {
            // In MongoDB aggregation expressions, arrays are always truthy.
            return true;
        }
        if (expr.isDocument()) {
            BsonDocument doc = expr.asDocument();
            if (doc.isEmpty()) {
                return true;
            }
            if (doc.size() == 1) {
                if (doc.containsKey("$literal")) {
                    return isConstantTrueExpr(doc.get("$literal"), depth + 1, scan);
                }
                if (doc.containsKey("$and") && doc.get("$and").isArray() && doc.getArray("$and").isEmpty()) {
                    return true;
                }
                if (doc.containsKey("$eq") && doc.get("$eq").isArray()) {
                    BsonArray args = doc.getArray("$eq");
                    if (args.size() == 2 && isLiteralBsonScalar(args.get(0)) && isLiteralBsonScalar(args.get(1))) {
                        return args.get(0).equals(args.get(1));
                    }
                }
                if (doc.containsKey("$ne") && doc.get("$ne").isArray()) {
                    BsonArray args = doc.getArray("$ne");
                    if (args.size() == 2 && isLiteralBsonScalar(args.get(0)) && isLiteralBsonScalar(args.get(1))) {
                        return !args.get(0).equals(args.get(1));
                    }
                }
                if (doc.containsKey("$not")) {
                    BsonValue inner = doc.get("$not");
                    if (inner.isArray() && inner.asArray().size() == 1) {
                        BsonValue arg = inner.asArray().get(0);
                        return arg.isBoolean() && !arg.asBoolean().getValue();
                    }
                    return inner.isBoolean() && !inner.asBoolean().getValue();
                }
            }
        }
        return false;
    }

    private static boolean isLiteralBsonScalar(BsonValue v) {
        if (v == null) {
            return false;
        }
        if (v.isString()) {
            return !v.asString().getValue().startsWith("$");
        }
        return v.isNumber() || v.isBoolean() || v.isNull() || v.isObjectId();
    }

    // -------------------------------------------------------------------------
    // Conjunctive Tenant Predicate Proof + In-Place OptzTenantContext Match
    // -------------------------------------------------------------------------

    MongoTenantMatchState analyzeTenantFilter(BsonDocument filter, String tenantField, int depth, ScanState scan) {
        if (filter == null || filter.isEmpty()) {
            return MongoTenantMatchState.NONE;
        }
        if (depth > scan.maxDepth || !scan.consume()) {
            throw new ComplexityExceededException("BSON tenant filter depth/node budget exceeded");
        }
        if (filter.containsKey("$query") && filter.get("$query").isDocument()) {
            return analyzeTenantFilter(filter.getDocument("$query"), tenantField, depth + 1, scan);
        }

        MongoTenantMatchState result = MongoTenantMatchState.NONE;
        if (filter.containsKey(tenantField)) {
            result = combineFilterStates(result, evaluateTenantPredicateValue(filter.get(tenantField)));
        }
        if (filter.containsKey("$and") && filter.get("$and").isArray()) {
            for (BsonValue branch : filter.getArray("$and")) {
                if (branch.isDocument()) {
                    result = combineFilterStates(result,
                            analyzeTenantFilter(branch.asDocument(), tenantField, depth + 1, scan));
                }
            }
        }
        return result;
    }

    private MongoTenantMatchState evaluateTenantPredicateValue(BsonValue value) {
        if (value == null || value.isNull()) {
            return MongoTenantMatchState.NONE;
        }
        if (value.isDocument()) {
            BsonDocument ops = value.asDocument();
            if (ops.isEmpty()) {
                return MongoTenantMatchState.NONE;
            }
            if (ops.size() == 1 && ops.containsKey("$eq")) {
                return matchSingleTenantScalar(ops.get("$eq"));
            }
            if (ops.size() == 1 && ops.containsKey("$in") && ops.get("$in").isArray()) {
                BsonArray arr = ops.getArray("$in");
                if (arr.isEmpty()) {
                    return MongoTenantMatchState.NONE;
                }
                if (arr.size() == 1) {
                    return matchSingleTenantScalar(arr.get(0));
                }
                if (OptzTenantContext.isActive()) {
                    boolean sawUnverifiable = false;
                    for (BsonValue elem : arr) {
                        MongoTenantMatchState elemState = matchSingleTenantScalar(elem);
                        if (elemState == MongoTenantMatchState.MISMATCHED || elemState == MongoTenantMatchState.NONE) {
                            return MongoTenantMatchState.MISMATCHED;
                        }
                        if (elemState == MongoTenantMatchState.UNVERIFIABLE) {
                            sawUnverifiable = true;
                        }
                    }
                    return sawUnverifiable ? MongoTenantMatchState.UNVERIFIABLE : MongoTenantMatchState.MULTI_VALUE;
                }
                for (BsonValue elem : arr) {
                    if (elem == null || elem.isNull() || elem.isRegularExpression() || elem.isDocument()) {
                        return MongoTenantMatchState.UNVERIFIABLE;
                    }
                }
                return MongoTenantMatchState.MULTI_VALUE;
            }
            return MongoTenantMatchState.NONE;
        }
        return matchSingleTenantScalar(value);
    }

    /** Supports both top-level ({@code "tenantId"}) and dot-nested ({@code "meta.tenantId"}) document fields. */
    private MongoTenantMatchState analyzeInsertedDocTenant(BsonDocument doc, String tenantField) {
        if (doc == null) {
            return MongoTenantMatchState.NONE;
        }
        if (doc.containsKey(tenantField)) {
            return matchSingleTenantScalar(doc.get(tenantField));
        }
        int dot = tenantField.indexOf('.');
        if (dot > 0) {
            BsonDocument current = doc;
            int start = 0;
            while (dot > 0) {
                String seg = tenantField.substring(start, dot);
                BsonValue next = current.get(seg);
                if (next == null || !next.isDocument()) {
                    return MongoTenantMatchState.NONE;
                }
                current = next.asDocument();
                start = dot + 1;
                dot = tenantField.indexOf('.', start);
            }
            String leaf = tenantField.substring(start);
            if (current.containsKey(leaf)) {
                return matchSingleTenantScalar(current.get(leaf));
            }
        }
        return MongoTenantMatchState.NONE;
    }

    private MongoTenantMatchState matchSingleTenantScalar(BsonValue value) {
        if (value == null || value.isNull() || value.getBsonType() == BsonType.UNDEFINED) {
            return MongoTenantMatchState.NONE;
        }
        if (value.isRegularExpression() || value.isDocument() || value.isArray()
                || value.isJavaScript() || value.isJavaScriptWithScope()) {
            return MongoTenantMatchState.NONE;
        }
        String canonical = canonicalizeTenantScalar(value);
        if (canonical == null) {
            return MongoTenantMatchState.UNVERIFIABLE;
        }
        if (OptzTenantContext.isActive()) {
            return OptzTenantContext.matches(canonical)
                    ? MongoTenantMatchState.MATCHED
                    : MongoTenantMatchState.MISMATCHED;
        }
        return MongoTenantMatchState.PRESENT_UNVERIFIED;
    }

    private static String canonicalizeTenantScalar(BsonValue v) {
        return switch (v.getBsonType()) {
            case STRING -> {
                String s = v.asString().getValue().trim();
                yield s.isEmpty() ? null : s;
            }
            case INT32 -> Integer.toString(v.asInt32().getValue());
            case INT64 -> Long.toString(v.asInt64().getValue());
            case OBJECT_ID -> v.asObjectId().getValue().toHexString();
            case DECIMAL128 -> v.asDecimal128().getValue().bigDecimalValue().stripTrailingZeros().toPlainString();
            default -> null;
        };
    }

    private static MongoTenantMatchState combineFilterStates(MongoTenantMatchState a, MongoTenantMatchState b) {
        if (a == MongoTenantMatchState.MISMATCHED || b == MongoTenantMatchState.MISMATCHED) {
            return MongoTenantMatchState.MISMATCHED;
        }
        if (a == MongoTenantMatchState.UNVERIFIABLE || b == MongoTenantMatchState.UNVERIFIABLE) {
            return MongoTenantMatchState.UNVERIFIABLE;
        }
        if (a == MongoTenantMatchState.MULTI_VALUE || b == MongoTenantMatchState.MULTI_VALUE) {
            return MongoTenantMatchState.MULTI_VALUE;
        }
        if (a == MongoTenantMatchState.MATCHED || b == MongoTenantMatchState.MATCHED) {
            return MongoTenantMatchState.MATCHED;
        }
        if (a == MongoTenantMatchState.PRESENT_UNVERIFIED || b == MongoTenantMatchState.PRESENT_UNVERIFIED) {
            return MongoTenantMatchState.PRESENT_UNVERIFIED;
        }
        return MongoTenantMatchState.NONE;
    }

    private static MongoTenantMatchState combineBatchFilterStates(MongoTenantMatchState a, MongoTenantMatchState b) {
        if (a == MongoTenantMatchState.MISMATCHED || b == MongoTenantMatchState.MISMATCHED) {
            return MongoTenantMatchState.MISMATCHED;
        }
        if (a == MongoTenantMatchState.NONE || b == MongoTenantMatchState.NONE) {
            return MongoTenantMatchState.NONE;
        }
        if (a == MongoTenantMatchState.UNVERIFIABLE || b == MongoTenantMatchState.UNVERIFIABLE) {
            return MongoTenantMatchState.UNVERIFIABLE;
        }
        if (a == MongoTenantMatchState.MULTI_VALUE || b == MongoTenantMatchState.MULTI_VALUE) {
            return MongoTenantMatchState.MULTI_VALUE;
        }
        if (a == MongoTenantMatchState.MATCHED && b == MongoTenantMatchState.MATCHED) {
            return MongoTenantMatchState.MATCHED;
        }
        return MongoTenantMatchState.PRESENT_UNVERIFIED;
    }

    private static MongoTenantMatchState combineInsertStates(MongoTenantMatchState a, MongoTenantMatchState b) {
        if (a == MongoTenantMatchState.MISMATCHED || b == MongoTenantMatchState.MISMATCHED) {
            return MongoTenantMatchState.MISMATCHED;
        }
        if (a == MongoTenantMatchState.NONE || b == MongoTenantMatchState.NONE) {
            return MongoTenantMatchState.NONE;
        }
        if (a == MongoTenantMatchState.UNVERIFIABLE || b == MongoTenantMatchState.UNVERIFIABLE) {
            return MongoTenantMatchState.UNVERIFIABLE;
        }
        if (a == MongoTenantMatchState.MATCHED && b == MongoTenantMatchState.MATCHED) {
            return MongoTenantMatchState.MATCHED;
        }
        return MongoTenantMatchState.PRESENT_UNVERIFIED;
    }

    // -------------------------------------------------------------------------
    // Update, Replacement & Pipeline Update Tenant Tampering Detection
    // -------------------------------------------------------------------------

    private record UpdateTamperResult(boolean tampered, boolean upsertSetsVerifiedTenant) {
        static final UpdateTamperResult CLEAN = new UpdateTamperResult(false, false);
    }

    private UpdateTamperResult analyzeUpdateTenantTampering(
            BsonDocument updateDoc,
            List<BsonDocument> updatePipeline,
            String tenantField,
            boolean upsert) {
        boolean upsertVerifiedTenant = false;
        if (updateDoc != null && !updateDoc.isEmpty()) {
            boolean isReplacementDoc = false;
            for (String k : updateDoc.keySet()) {
                if (k == null || !k.startsWith("$")) {
                    isReplacementDoc = true;
                    break;
                }
            }
            if (isReplacementDoc) {
                MongoTenantMatchState state = analyzeInsertedDocTenant(updateDoc, tenantField);
                boolean bad = state == MongoTenantMatchState.NONE
                        || state == MongoTenantMatchState.MISMATCHED
                        || state == MongoTenantMatchState.UNVERIFIABLE;
                return new UpdateTamperResult(bad, !bad);
            }
            for (Map.Entry<String, BsonValue> entry : updateDoc.entrySet()) {
                String op = entry.getKey();
                BsonValue val = entry.getValue();
                if (UPDATE_MUTATION_OPERATORS.contains(op) && val.isDocument()) {
                    BsonDocument target = val.asDocument();
                    for (Map.Entry<String, BsonValue> fieldEntry : target.entrySet()) {
                        if (matchesFieldPath(fieldEntry.getKey(), tenantField)) {
                            return new UpdateTamperResult(true, false);
                        }
                        if ("$rename".equals(op) && fieldEntry.getValue().isString()
                                && matchesFieldPath(fieldEntry.getValue().asString().getValue(), tenantField)) {
                            return new UpdateTamperResult(true, false);
                        }
                    }
                } else if ("$setOnInsert".equals(op) && val.isDocument()) {
                    BsonDocument soi = val.asDocument();
                    for (Map.Entry<String, BsonValue> fieldEntry : soi.entrySet()) {
                        if (matchesFieldPath(fieldEntry.getKey(), tenantField)) {
                            if (!upsert) {
                                return new UpdateTamperResult(true, false);
                            }
                            MongoTenantMatchState state = fieldEntry.getKey().equals(tenantField)
                                    ? matchSingleTenantScalar(fieldEntry.getValue())
                                    : analyzeInsertedDocTenant(soi, tenantField);
                            if (state == MongoTenantMatchState.NONE
                                    || state == MongoTenantMatchState.MISMATCHED
                                    || state == MongoTenantMatchState.UNVERIFIABLE) {
                                return new UpdateTamperResult(true, false);
                            }
                            upsertVerifiedTenant = true;
                        }
                    }
                }
            }
        }
        for (BsonDocument stage : updatePipeline) {
            for (Map.Entry<String, BsonValue> entry : stage.entrySet()) {
                String stageOp = entry.getKey();
                BsonValue stageVal = entry.getValue();
                if (("$set".equals(stageOp) || "$addFields".equals(stageOp)) && stageVal.isDocument()) {
                    for (String k : stageVal.asDocument().keySet()) {
                        if (matchesFieldPath(k, tenantField)) {
                            return new UpdateTamperResult(true, false);
                        }
                    }
                } else if ("$unset".equals(stageOp)) {
                    if (stageVal.isString() && matchesFieldPath(stageVal.asString().getValue(), tenantField)) {
                        return new UpdateTamperResult(true, false);
                    }
                    if (stageVal.isArray()) {
                        for (BsonValue item : stageVal.asArray()) {
                            if (item.isString() && matchesFieldPath(item.asString().getValue(), tenantField)) {
                                return new UpdateTamperResult(true, false);
                            }
                        }
                    }
                } else if ("$project".equals(stageOp) && stageVal.isDocument()) {
                    if (projectStageTampersTenant(stageVal.asDocument(), tenantField)) {
                        return new UpdateTamperResult(true, false);
                    }
                } else if ("$replaceRoot".equals(stageOp) || "$replaceWith".equals(stageOp)) {
                    return new UpdateTamperResult(true, false);
                }
            }
        }
        return new UpdateTamperResult(false, upsertVerifiedTenant);
    }

    private static boolean projectStageTampersTenant(BsonDocument proj, String tenantField) {
        if (proj.isEmpty()) {
            return true;
        }
        boolean hasNonIdInclusion = false;
        boolean preservesTenantVerbatim = false;
        for (Map.Entry<String, BsonValue> e : proj.entrySet()) {
            String key = e.getKey();
            BsonValue v = e.getValue();
            boolean isZero = (v.isNumber() && v.asNumber().intValue() == 0)
                    || (v.isBoolean() && !v.asBoolean().getValue());
            boolean isOne = (v.isNumber() && v.asNumber().intValue() == 1)
                    || (v.isBoolean() && v.asBoolean().getValue());
            if (matchesFieldPath(key, tenantField)) {
                if (isZero || !isOne) {
                    return true;
                }
                if (key.equals(tenantField)) {
                    preservesTenantVerbatim = true;
                }
            }
            if (!"_id".equals(key) && !isZero) {
                hasNonIdInclusion = true;
            }
        }
        return hasNonIdInclusion && !preservesTenantVerbatim;
    }

    /** Matches exact field, child path ({@code tenantId.sub}), AND parent container overwrite ({@code meta} for {@code meta.tenantId}). */
    private static boolean matchesFieldPath(String path, String tenantField) {
        return path != null && (path.equals(tenantField)
                || path.startsWith(tenantField + ".")
                || tenantField.startsWith(path + "."));
    }

    // -------------------------------------------------------------------------
    // Aggregation Pipeline Inspection
    // -------------------------------------------------------------------------

    private void inspectPipeline(
            List<BsonDocument> stages,
            String tenantField,
            PipelineSummary summary,
            int depth,
            ScanState scan) {
        if (depth > scan.maxDepth) {
            throw new ComplexityExceededException("Aggregation pipeline nesting depth exceeded");
        }
        boolean evaluatedLeadingStage = false;
        for (BsonDocument stage : stages) {
            if (stage == null || stage.isEmpty()) {
                continue;
            }
            summary.totalStageCount++;
            for (Map.Entry<String, BsonValue> entry : stage.entrySet()) {
                String op = entry.getKey();
                BsonValue val = entry.getValue();

                if (!evaluatedLeadingStage && depth == 0) {
                    evaluatedLeadingStage = true;
                    if ("$match".equals(op) && val.isDocument()) {
                        BsonDocument matchDoc = val.asDocument();
                        summary.leadingTenantState = analyzeTenantFilter(matchDoc, tenantField, depth + 1, scan);
                        summary.seenPriorMatch = true;
                        FilterEsrInfo esr = extractFilterEsr(matchDoc, 0, scan.maxDepth);
                        summary.equalityFilterFields.addAll(esr.equalityFields);
                        summary.rangeFilterFields.addAll(esr.rangeFields);
                        summary.negativeFilterFields.addAll(esr.negativeFields);
                        if (esr.hasTextOrGeo) {
                            summary.optimizerFlags |= MongoOperationInfo.FLAG_HAS_TEXT_OR_GEO;
                        }
                    } else if ("$geoNear".equals(op) && val.isDocument()) {
                        BsonDocument q = getDocOrNull(val.asDocument(), "query");
                        summary.leadingTenantState = analyzeTenantFilter(q, tenantField, depth + 1, scan);
                        summary.seenPriorMatch = true;
                        summary.optimizerFlags |= MongoOperationInfo.FLAG_HAS_TEXT_OR_GEO;
                    } else if ("$search".equals(op) || "$vectorSearch".equals(op)) {
                        summary.seenPriorMatch = true;
                        summary.optimizerFlags |= MongoOperationInfo.FLAG_HAS_TEXT_OR_GEO;
                    }
                } else if (depth == 0 && "$match".equals(op) && val.isDocument()) {
                    summary.seenPriorMatch = true;
                    // Post-$group $match acts as SQL HAVING over grouped output fields and cannot be
                    // pushed before $group; likewise filters on $lookup `as` fields or $unwind paths.
                    if (!summary.seenGroup
                            && summary.seenRowChangingStage
                            && matchesRootField(val.asDocument(), summary.lookupAsFields, summary.unwoundPaths)) {
                        summary.optimizerFlags |= MongoOperationInfo.FLAG_LATE_MATCH_AFTER_LOOKUP_OR_UNWIND;
                    }
                } else if (depth == 0 && ("$geoNear".equals(op) || "$search".equals(op) || "$vectorSearch".equals(op))) {
                    summary.seenPriorMatch = true;
                    summary.optimizerFlags |= MongoOperationInfo.FLAG_HAS_TEXT_OR_GEO;
                }

                if ("$out".equals(op)) {
                    summary.hasWriteStage = true;
                    summary.hasOutStage = true;
                    String target = null;
                    if (val.isString()) {
                        target = val.asString().getValue();
                    } else if (val.isDocument()) {
                        target = getStringOrNull(val.asDocument(), "coll");
                    }
                    if (target != null && !target.isEmpty()) {
                        summary.referencedCollections.add(target);
                        summary.unscopedReferencedCollections.add(target);
                        summary.writeTargetCollections.add(target);
                    }
                } else if ("$merge".equals(op)) {
                    summary.hasWriteStage = true;
                    String target = null;
                    if (val.isString()) {
                        target = val.asString().getValue();
                    } else if (val.isDocument()) {
                        BsonValue into = val.asDocument().get("into");
                        if (into != null && into.isString()) {
                            target = into.asString().getValue();
                        } else if (into != null && into.isDocument()) {
                            target = getStringOrNull(into.asDocument(), "coll");
                        }
                    }
                    if (target != null && !target.isEmpty()) {
                        summary.referencedCollections.add(target);
                        summary.unscopedReferencedCollections.add(target);
                        summary.writeTargetCollections.add(target);
                    }
                } else if ("$lookup".equals(op) && val.isDocument()) {
                    summary.lookupCount++;
                    summary.optimizerFlags |= MongoOperationInfo.FLAG_HAS_LOOKUP;
                    BsonDocument lookup = val.asDocument();
                    String from = getStringOrNull(lookup, "from");
                    String localField = getStringOrNull(lookup, "localField");
                    String foreignField = getStringOrNull(lookup, "foreignField");
                    String asField = getStringOrNull(lookup, "as");
                    BsonArray innerPipe = getArrayOrNull(lookup, "pipeline");
                    List<BsonDocument> innerDocs = innerPipe != null ? extractDocList(innerPipe) : List.of();
                    boolean pipelineStartsWithMatch = startsWithFilteringStage(innerDocs);
                    if (depth == 0) {
                        summary.seenLookup = true;
                        summary.seenRowChangingStage = true;
                        if (asField != null && !asField.isBlank()) {
                            summary.lookupAsFields.add(asField);
                        }
                        summary.lookupRefs.add(new MongoLookupRef(
                                from, localField, foreignField, asField, innerPipe != null, pipelineStartsWithMatch));
                        // MongoDB 5+ auto-pushes down localField+foreignField; only pipeline-only $lookup lacks pushdown.
                        if (innerPipe != null && (foreignField == null || foreignField.isBlank())
                                && !pipelineStartsWithMatch) {
                            summary.optimizerFlags |= MongoOperationInfo.FLAG_PIPELINE_LOOKUP_NO_MATCH;
                        }
                    }
                    if (from != null) {
                        summary.referencedCollections.add(from);
                        if (innerPipe == null || !hasLeadingTenantMatch(innerDocs, tenantField, depth + 1, scan)) {
                            summary.unscopedReferencedCollections.add(from);
                        }
                        if (innerPipe != null) {
                            inspectPipeline(innerDocs, tenantField, summary, depth + 1, scan);
                        }
                    }
                    if (depth == 0) {
                        summary.finalInclusionProjection = false;
                        summary.limit = null; // row amplification invalidates earlier $limit
                    }
                } else if ("$unionWith".equals(op)) {
                    if (val.isString()) {
                        String from = val.asString().getValue();
                        summary.referencedCollections.add(from);
                        summary.unscopedReferencedCollections.add(from);
                    } else if (val.isDocument()) {
                        BsonDocument uw = val.asDocument();
                        String from = getStringOrNull(uw, "coll");
                        if (from != null) {
                            summary.referencedCollections.add(from);
                            BsonArray innerPipe = getArrayOrNull(uw, "pipeline");
                            if (innerPipe == null || !hasLeadingTenantMatch(extractDocList(innerPipe), tenantField, depth + 1, scan)) {
                                summary.unscopedReferencedCollections.add(from);
                            }
                            if (innerPipe != null) {
                                inspectPipeline(extractDocList(innerPipe), tenantField, summary, depth + 1, scan);
                            }
                        }
                    }
                    if (depth == 0) {
                        summary.finalInclusionProjection = false;
                        summary.limit = null; // union appends unbounded rows after earlier $limit
                    }
                } else if ("$graphLookup".equals(op) && val.isDocument()) {
                    summary.lookupCount++;
                    summary.optimizerFlags |= MongoOperationInfo.FLAG_HAS_LOOKUP;
                    BsonDocument gl = val.asDocument();
                    String from = getStringOrNull(gl, "from");
                    if (from != null) {
                        summary.referencedCollections.add(from);
                        BsonDocument restrict = getDocOrNull(gl, "restrictSearchWithMatch");
                        MongoTenantMatchState rs = analyzeTenantFilter(restrict, tenantField, depth + 1, scan);
                        if (!isSatisfiedTenantState(rs)) {
                            summary.unscopedReferencedCollections.add(from);
                        }
                    }
                    if (depth == 0) {
                        summary.seenLookup = true;
                        summary.seenRowChangingStage = true;
                        summary.finalInclusionProjection = false;
                        summary.limit = null;
                    }
                } else if ("$unwind".equals(op) && depth == 0) {
                    summary.optimizerFlags |= MongoOperationInfo.FLAG_HAS_UNWIND;
                    summary.seenRowChangingStage = true;
                    summary.limit = null; // $unwind multiplies rows, invalidating any earlier $limit
                    String unwindPath = extractUnwindPath(val);
                    if (unwindPath != null && !unwindPath.isEmpty()) {
                        summary.unwoundPaths.add(unwindPath);
                    }
                } else if ("$sort".equals(op) && val.isDocument() && depth == 0) {
                    summary.optimizerFlags |= MongoOperationInfo.FLAG_HAS_SORT;
                    if (summary.sortFields.isEmpty() && !summary.seenRowChangingStage) {
                        summary.sortFields.addAll(extractSortFields(val.asDocument()));
                    }
                } else if ("$facet".equals(op) && val.isDocument()) {
                    if (depth == 0) {
                        summary.optimizerFlags |= MongoOperationInfo.FLAG_HAS_FACET;
                        if (!summary.seenPriorMatch) {
                            summary.optimizerFlags |= MongoOperationInfo.FLAG_FACET_NO_PRIOR_MATCH;
                        }
                    }
                    for (BsonValue facetVal : val.asDocument().values()) {
                        if (facetVal.isArray()) {
                            inspectPipeline(extractDocList(facetVal.asArray()), tenantField, summary, depth + 1, scan);
                        }
                    }
                    if (depth == 0) {
                        summary.finalInclusionProjection = false;
                        summary.limit = null;
                    }
                } else if ("$documents".equals(op)) {
                    summary.hasDocumentsStage = true;
                } else if (ADMIN_PIPELINE_STAGES.contains(op)) {
                    summary.hasAdminStage = true;
                } else if ("$limit".equals(op) && val.isNumber() && depth == 0) {
                    long raw = val.asNumber().longValue();
                    int lim = raw > Integer.MAX_VALUE ? Integer.MAX_VALUE : (raw <= 0 ? Integer.MAX_VALUE : (int) raw);
                    summary.limit = summary.limit == null ? lim : Math.min(summary.limit, lim);
                } else if ("$skip".equals(op) && val.isNumber() && depth == 0) {
                    long raw = val.asNumber().longValue();
                    int sk = raw > Integer.MAX_VALUE ? Integer.MAX_VALUE : (raw < 0 ? 0 : (int) raw);
                    summary.skip = summary.skip == null ? sk : Math.max(summary.skip, sk);
                } else if ("$project".equals(op) && val.isDocument() && depth == 0) {
                    BsonDocument projDoc = val.asDocument();
                    if (!summary.seenLookup) {
                        summary.seenProjectBeforeLookup = true;
                    } else if (!summary.seenProjectBeforeLookup
                            && !onlyProjectsLookupFields(projDoc, summary.lookupAsFields)) {
                        summary.optimizerFlags |= MongoOperationInfo.FLAG_LATE_PROJECT_AFTER_LOOKUP;
                    }
                    ProjectionInfo p = extractProjection(projDoc);
                    if (p.explicit) {
                        summary.hasExplicitProjection = true;
                        summary.projectedFields.addAll(p.included);
                        summary.excludedFields.addAll(p.excluded);
                        summary.finalInclusionProjection = p.inclusion;
                        if (p.explicitIdInclude) {
                            summary.optimizerFlags |= MongoOperationInfo.FLAG_EXPLICIT_ID_INCLUDE;
                        }
                        if (p.explicitIdExclude) {
                            summary.optimizerFlags |= MongoOperationInfo.FLAG_EXPLICIT_ID_EXCLUDE;
                        }
                        if (p.hasComputedExpr) {
                            summary.optimizerFlags |= MongoOperationInfo.FLAG_PROJECTION_HAS_COMPUTED_EXPR;
                        }
                    }
                } else if ("$group".equals(op) && depth == 0) {
                    summary.seenRowChangingStage = true;
                    summary.seenGroup = true;
                    summary.hasExplicitProjection = true;
                    summary.finalInclusionProjection = true;
                } else if (("$replaceRoot".equals(op) || "$replaceWith".equals(op)) && depth == 0) {
                    summary.finalInclusionProjection = false;
                }
            }
        }
    }

    private boolean hasLeadingTenantMatch(
            List<BsonDocument> innerStages,
            String tenantField,
            int depth,
            ScanState scan) {
        if (innerStages.isEmpty()) {
            return false;
        }
        BsonDocument first = innerStages.get(0);
        if (!first.containsKey("$match") || !first.get("$match").isDocument()) {
            return false;
        }
        return isSatisfiedTenantState(analyzeTenantFilter(first.getDocument("$match"), tenantField, depth, scan));
    }

    private boolean isSatisfiedTenantState(MongoTenantMatchState state) {
        if (OptzTenantContext.isActive() && config.tenant().verifyTenantContext()) {
            return state == MongoTenantMatchState.MATCHED
                    || (state == MongoTenantMatchState.MULTI_VALUE && config.tenant().allowMultiTenantIn());
        }
        return state == MongoTenantMatchState.MATCHED
                || state == MongoTenantMatchState.PRESENT_UNVERIFIED
                || (state == MongoTenantMatchState.MULTI_VALUE && config.tenant().allowMultiTenantIn());
    }

    // -------------------------------------------------------------------------
    // Recursive Tree Scanner (Server-Side JS, Regex, Field References, Complexity)
    // -------------------------------------------------------------------------

    private void scanTree(BsonValue node, int depth, ScanState scan, boolean collectFieldRefs) {
        if (node == null) {
            return;
        }
        if (depth > scan.maxDepth || !scan.consume()) {
            throw new ComplexityExceededException(
                    "BSON complexity budget exceeded (maxDepth=" + scan.maxDepth + ", maxNodes=" + scan.maxNodes + ")");
        }
        if (node.isJavaScript() || node.isJavaScriptWithScope()) {
            scan.flagServerJs("BSON JavaScript value detected");
            return;
        }
        if (node.isRegularExpression()) {
            BsonRegularExpression re = node.asRegularExpression();
            checkRegex(re.getPattern(), re.getOptions(), scan);
            return;
        }
        if (collectFieldRefs && node.isString()) {
            String s = node.asString().getValue();
            if ("$$ROOT".equals(s) || "$$CURRENT".equals(s)) {
                scan.referencesWholeRoot = true;
            } else if (s.startsWith("$") && s.length() > 1 && !s.startsWith("$$")) {
                scan.referencedFields.add(s.substring(1));
            }
            return;
        }
        if (node.isDocument()) {
            BsonDocument doc = node.asDocument();
            if (doc.containsKey("$regex")) {
                BsonValue reVal = doc.get("$regex");
                String options = doc.containsKey("$options") && doc.get("$options").isString()
                        ? doc.getString("$options").getValue() : "";
                if (reVal.isString()) {
                    checkRegex(reVal.asString().getValue(), options, scan);
                } else if (reVal.isRegularExpression()) {
                    BsonRegularExpression re = reVal.asRegularExpression();
                    checkRegex(re.getPattern(), options.isEmpty() ? re.getOptions() : options, scan);
                }
            }
            for (Map.Entry<String, BsonValue> entry : doc.entrySet()) {
                String key = entry.getKey();
                if (SERVER_JS_KEYS.contains(key)) {
                    scan.flagServerJs("server-side JavaScript operator " + key + " is forbidden");
                }
                if (collectFieldRefs && key != null && !key.isEmpty() && !key.startsWith("$")) {
                    scan.referencedFields.add(key);
                }
                scanTree(entry.getValue(), depth + 1, scan, collectFieldRefs);
            }
        } else if (node.isArray()) {
            for (BsonValue item : node.asArray()) {
                scanTree(item, depth + 1, scan, collectFieldRefs);
            }
        }
    }

    private static void checkRegex(String pattern, String options, ScanState scan) {
        if (pattern == null) {
            return;
        }
        String opts = options == null ? "" : options;
        if (!pattern.startsWith("^")) {
            scan.flagRegex("unanchored $regex without leading '^' prevents B-Tree index range scan");
        } else if (pattern.startsWith("^.*") || pattern.startsWith("^.+")) {
            scan.flagRegex("leading wildcard $regex ('^.*'/'^.+') defeats index prefix scan");
        } else if (opts.indexOf('m') >= 0) {
            scan.flagRegex("multiline ('m') $regex with '^' prevents B-Tree index prefix scan");
        } else if (opts.indexOf('i') >= 0 && !scan.hasCollation) {
            scan.flagRegex("case-insensitive ('i') $regex without matching Collation cannot use B-Tree index bounds");
        }
    }

    // -------------------------------------------------------------------------
    // Projection & BSON Conversion Helpers
    // -------------------------------------------------------------------------

    private static ProjectionInfo extractProjection(BsonDocument proj) {
        if (proj == null || proj.isEmpty()) {
            return new ProjectionInfo(false, false, Set.of(), Set.of(), false, false, false);
        }
        Set<String> included = new LinkedHashSet<>();
        Set<String> excluded = new LinkedHashSet<>();
        boolean hasNonIdInclusion = false;
        boolean hasNonIdExclusion = false;
        boolean explicitIdInclude = false;
        boolean explicitIdExclude = false;
        boolean hasComputedExpr = false;
        for (Map.Entry<String, BsonValue> e : proj.entrySet()) {
            String field = e.getKey();
            BsonValue v = e.getValue();
            boolean isZero = (v.isNumber() && v.asNumber().intValue() == 0)
                    || (v.isBoolean() && !v.asBoolean().getValue());
            if (isZero) {
                excluded.add(field);
                if ("_id".equals(field)) {
                    explicitIdExclude = true;
                } else {
                    hasNonIdExclusion = true;
                }
            } else {
                boolean isPureInclude = (v.isNumber() && v.asNumber().intValue() == 1)
                        || (v.isBoolean() && v.asBoolean().getValue());
                if (!isPureInclude) {
                    hasComputedExpr = true;
                }
                included.add(field);
                if ("_id".equals(field)) {
                    explicitIdInclude = true;
                } else {
                    hasNonIdInclusion = true;
                }
            }
        }
        boolean inclusion = hasNonIdInclusion && !hasNonIdExclusion;
        return new ProjectionInfo(true, inclusion, included, excluded, explicitIdInclude, explicitIdExclude, hasComputedExpr);
    }

    private static FilterEsrInfo extractFilterEsr(BsonDocument filter, int depth, int maxDepth) {
        FilterEsrInfo out = new FilterEsrInfo();
        if (filter == null || filter.isEmpty()) {
            return out;
        }
        collectFilterEsr(filter, depth, maxDepth, out);
        return out;
    }

    private static void collectFilterEsr(BsonDocument doc, int depth, int maxDepth, FilterEsrInfo out) {
        if (doc == null || depth > maxDepth) {
            return;
        }
        for (Map.Entry<String, BsonValue> e : doc.entrySet()) {
            String key = e.getKey();
            BsonValue val = e.getValue();
            if (key == null || key.isEmpty() || "$comment".equals(key)) {
                continue;
            }
            if ("$and".equals(key) && val.isArray()) {
                for (BsonValue item : val.asArray()) {
                    if (item.isDocument()) {
                        collectFilterEsr(item.asDocument(), depth + 1, maxDepth, out);
                    }
                }
                continue;
            }
            if ("$text".equals(key)) {
                out.hasTextOrGeo = true;
                continue;
            }
            if (key.startsWith("$")) {
                continue;
            }
            if (val.isDocument()) {
                BsonDocument opDoc = val.asDocument();
                boolean hasOp = false;
                for (Map.Entry<String, BsonValue> opEntry : opDoc.entrySet()) {
                    String op = opEntry.getKey();
                    if (op == null || !op.startsWith("$")) {
                        continue;
                    }
                    hasOp = true;
                    switch (op) {
                        case "$eq" -> out.equalityFields.add(key);
                        case "$in" -> {
                            // Per MongoDB ESR rules, single-value $in acts as Equality, while multi-value $in
                            // behaves like a Range when combined with sort() (placing it before sort causes in-memory SORT).
                            BsonValue inVal = opEntry.getValue();
                            if (inVal != null && inVal.isArray() && inVal.asArray().size() <= 1) {
                                out.equalityFields.add(key);
                            } else {
                                out.rangeFields.add(key);
                            }
                        }
                        case "$gt", "$gte", "$lt", "$lte", "$regex" -> out.rangeFields.add(key);
                        case "$ne", "$nin", "$not" -> out.negativeFields.add(key);
                        case "$exists" -> {
                            BsonValue ev = opEntry.getValue();
                            if (ev.isBoolean() && !ev.asBoolean().getValue()) {
                                out.negativeFields.add(key);
                            }
                        }
                        case "$near", "$nearSphere", "$geoWithin", "$geoIntersects" -> out.hasTextOrGeo = true;
                        default -> {
                        }
                    }
                }
                if (!hasOp) {
                    out.equalityFields.add(key);
                }
            } else if (val.isRegularExpression()) {
                out.rangeFields.add(key);
            } else {
                out.equalityFields.add(key);
            }
        }
    }

    private static List<MongoSortField> extractSortFields(BsonDocument sortDoc) {
        if (sortDoc == null || sortDoc.isEmpty()) {
            return List.of();
        }
        List<MongoSortField> out = new ArrayList<>(sortDoc.size());
        for (Map.Entry<String, BsonValue> e : sortDoc.entrySet()) {
            String field = e.getKey();
            BsonValue v = e.getValue();
            if (field == null || field.isEmpty() || field.startsWith("$")) {
                continue;
            }
            if (v.isNumber()) {
                int dir = v.asNumber().intValue() < 0 ? -1 : 1;
                out.add(new MongoSortField(field, dir));
            }
        }
        return out;
    }

    private static boolean startsWithFilteringStage(List<BsonDocument> stages) {
        if (stages == null || stages.isEmpty()) {
            return false;
        }
        BsonDocument first = stages.get(0);
        return first != null && (first.containsKey("$match")
                || first.containsKey("$geoNear")
                || first.containsKey("$search")
                || first.containsKey("$vectorSearch"));
    }

    private static String extractUnwindPath(BsonValue val) {
        String raw = null;
        if (val.isString()) {
            raw = val.asString().getValue();
        } else if (val.isDocument()) {
            raw = getStringOrNull(val.asDocument(), "path");
        }
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.startsWith("$") ? trimmed.substring(1) : trimmed;
    }

    private static boolean onlyProjectsLookupFields(BsonDocument projDoc, Set<String> lookupAsFields) {
        if (projDoc == null || projDoc.isEmpty() || lookupAsFields.isEmpty()) {
            return false;
        }
        boolean sawAny = false;
        for (String key : projDoc.keySet()) {
            if ("_id".equals(key)) {
                continue;
            }
            sawAny = true;
            if (!matchesDerivedPath(key, lookupAsFields)) {
                return false;
            }
        }
        return sawAny;
    }

    private static boolean matchesRootField(
            BsonDocument matchDoc, Set<String> lookupAsFields, Set<String> unwoundPaths) {
        if (matchDoc == null || matchDoc.isEmpty()) {
            return false;
        }
        for (String key : matchDoc.keySet()) {
            if (key == null || key.isEmpty() || key.startsWith("$")) {
                continue;
            }
            if (matchesDerivedPath(key, lookupAsFields) || matchesDerivedPath(key, unwoundPaths)) {
                continue;
            }
            return true;
        }
        return false;
    }

    private static boolean matchesDerivedPath(String field, Set<String> prefixes) {
        for (String prefix : prefixes) {
            if (field.equals(prefix) || field.startsWith(prefix + ".")) {
                return true;
            }
        }
        return false;
    }

    private static CodecRegistry effectiveRegistry(CodecRegistry registry) {
        return registry != null ? registry : MongoClientSettings.getDefaultCodecRegistry();
    }

    BsonDocument toBsonDoc(Bson bson, CodecRegistry registry) {
        return toBsonDoc(bson, registry, new int[] {config.maxBsonNodes()});
    }

    private BsonDocument toBsonDoc(Bson bson, CodecRegistry registry, int[] remainingNodes) {
        if (bson == null) {
            return null;
        }
        if (bson instanceof BsonDocument bd) {
            if (remainingNodes[0] <= 0) {
                throw new ComplexityExceededException("BSON node budget exceeded before conversion");
            }
            remainingNodes[0]--;
            return bd;
        }
        checkRawDepthAndNodes(bson, 0, config.maxBsonDepth(), remainingNodes);
        return bson.toBsonDocument(BsonDocument.class, registry);
    }

    private List<BsonDocument> toBsonDocList(List<? extends Bson> list, CodecRegistry registry) {
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        if (list.size() > config.maxBsonNodes()) {
            throw new ComplexityExceededException("Pipeline stage count exceeded maxBsonNodes=" + config.maxBsonNodes());
        }
        int[] sharedRemainingNodes = new int[] {config.maxBsonNodes()};
        List<BsonDocument> out = new ArrayList<>(list.size());
        for (Bson item : list) {
            if (item != null) {
                out.add(toBsonDoc(item, registry, sharedRemainingNodes));
            }
        }
        return out;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private BsonDocument toDocumentForInspection(Object obj, CodecRegistry registry) {
        if (obj == null) {
            return null;
        }
        if (obj instanceof BsonDocument bd) {
            return bd;
        }
        checkRawDepthAndNodes(obj, 0, config.maxBsonDepth(), new int[] {config.maxBsonNodes()});
        if (obj instanceof Bson b) {
            return b.toBsonDocument(BsonDocument.class, registry);
        }
        if (obj instanceof Map<?, ?> map) {
            Document doc = new Document();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (e.getKey() != null) {
                    doc.put(e.getKey().toString(), e.getValue());
                }
            }
            return doc.toBsonDocument(BsonDocument.class, registry);
        }
        try {
            Codec codec = registry.get(obj.getClass());
            return new BsonDocumentWrapper<>(obj, codec);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Bounds BOTH recursion depth AND total visited node count BEFORE {@code DocumentCodec}
     * conversion to block exponential DAG and flat-document CPU/RAM DoS attacks.
     */
    private static void checkRawDepthAndNodes(Object value, int depth, int maxDepth, int[] remainingNodes) {
        if (value == null) {
            return;
        }
        if (depth > maxDepth) {
            throw new ComplexityExceededException("BSON nesting depth exceeded maxDepth=" + maxDepth);
        }
        if (remainingNodes[0] <= 0) {
            throw new ComplexityExceededException("BSON node budget exceeded before conversion");
        }
        remainingNodes[0]--;
        if (value instanceof Map<?, ?> map) {
            for (Object v : map.values()) {
                checkRawDepthAndNodes(v, depth + 1, maxDepth, remainingNodes);
            }
        } else if (value instanceof Collection<?> col) {
            for (Object v : col) {
                checkRawDepthAndNodes(v, depth + 1, maxDepth, remainingNodes);
            }
        } else if (value instanceof Object[] arr) {
            for (Object v : arr) {
                checkRawDepthAndNodes(v, depth + 1, maxDepth, remainingNodes);
            }
        }
    }

    private static List<BsonDocument> extractDocList(BsonArray arr) {
        List<BsonDocument> out = new ArrayList<>(arr.size());
        for (BsonValue item : arr) {
            if (item.isDocument()) {
                out.add(item.asDocument());
            }
        }
        return out;
    }

    private static BsonDocument getDocOrNull(BsonDocument doc, String key) {
        if (doc == null || !doc.containsKey(key)) {
            return null;
        }
        BsonValue v = doc.get(key);
        return v != null && v.isDocument() ? v.asDocument() : null;
    }

    private static BsonArray getArrayOrNull(BsonDocument doc, String key) {
        if (doc == null || !doc.containsKey(key)) {
            return null;
        }
        BsonValue v = doc.get(key);
        return v != null && v.isArray() ? v.asArray() : null;
    }

    private static String getStringOrNull(BsonDocument doc, String key) {
        if (doc == null || !doc.containsKey(key)) {
            return null;
        }
        BsonValue v = doc.get(key);
        return v != null && v.isString() ? v.asString().getValue() : null;
    }

    private MongoOperationInfo failedOp(
            MongoOperationKind kind, String database, String collection, ParseStatus status, String error) {
        String fp = BsonShapeFingerprinter.fingerprint(
                kind, database, collection, null, null, 1, 1);
        Set<String> refs = collection == null || collection.isEmpty() ? Set.of() : Set.of(collection);
        return new MongoOperationInfo(
                kind, database, collection, fp, status, error,
                false, false, null, false, null,
                null, null, false, 0, 0, false, false, false, false,
                refs, Set.of(), Set.of(),
                MongoTenantMatchState.NONE, MongoTenantMatchState.NONE, false, false, false,
                false, false, Set.of(), Set.of(), Set.of(),
                null, false, false, false);
    }

    private record ProjectionInfo(
            boolean explicit,
            boolean inclusion,
            Set<String> included,
            Set<String> excluded,
            boolean explicitIdInclude,
            boolean explicitIdExclude,
            boolean hasComputedExpr) {
        ProjectionInfo(boolean explicit, boolean inclusion, Set<String> included, Set<String> excluded) {
            this(explicit, inclusion, included, excluded, false, false, false);
        }
    }

    private static final class FilterEsrInfo {
        final Set<String> equalityFields = new LinkedHashSet<>();
        final Set<String> rangeFields = new LinkedHashSet<>();
        final Set<String> negativeFields = new LinkedHashSet<>();
        boolean hasTextOrGeo;
    }

    private static final class PipelineSummary {
        MongoTenantMatchState leadingTenantState = MongoTenantMatchState.NONE;
        boolean hasWriteStage;
        boolean hasOutStage;
        boolean hasAdminStage;
        boolean hasDocumentsStage;
        int totalStageCount;
        int lookupCount;
        Integer limit;
        Integer skip;
        boolean hasExplicitProjection;
        boolean finalInclusionProjection;
        boolean seenPriorMatch;
        boolean seenLookup;
        boolean seenProjectBeforeLookup;
        boolean seenRowChangingStage;
        boolean seenGroup;
        int optimizerFlags;
        final Set<String> lookupAsFields = new LinkedHashSet<>();
        final Set<String> unwoundPaths = new LinkedHashSet<>();
        final Set<String> equalityFilterFields = new LinkedHashSet<>();
        final Set<String> rangeFilterFields = new LinkedHashSet<>();
        final Set<String> negativeFilterFields = new LinkedHashSet<>();
        final List<MongoSortField> sortFields = new ArrayList<>();
        final List<MongoLookupRef> lookupRefs = new ArrayList<>();
        final Set<String> referencedCollections = new LinkedHashSet<>();
        final Set<String> unscopedReferencedCollections = new LinkedHashSet<>();
        final Set<String> writeTargetCollections = new LinkedHashSet<>();
        final Set<String> projectedFields = new LinkedHashSet<>();
        final Set<String> excludedFields = new LinkedHashSet<>();
    }

    private static final class ScanState {
        final int maxDepth;
        final int maxNodes;
        final boolean hasCollation;
        int remainingNodes;
        boolean serverJsDetected;
        String serverJsReason;
        boolean unanchoredRegexDetected;
        String unanchoredRegexReason;
        boolean referencesWholeRoot;
        final Set<String> referencedFields = new LinkedHashSet<>();

        ScanState(int maxDepth, int maxNodes, boolean hasCollation) {
            this.maxDepth = maxDepth;
            this.maxNodes = maxNodes;
            this.hasCollation = hasCollation;
            this.remainingNodes = maxNodes;
        }

        boolean consume() {
            if (remainingNodes <= 0) {
                return false;
            }
            remainingNodes--;
            return true;
        }

        void flagServerJs(String reason) {
            if (!serverJsDetected) {
                serverJsDetected = true;
                serverJsReason = reason;
            }
        }

        void flagRegex(String reason) {
            if (!unanchoredRegexDetected) {
                unanchoredRegexDetected = true;
                unanchoredRegexReason = reason;
            }
        }
    }

    private static final class ComplexityExceededException extends RuntimeException {
        ComplexityExceededException(String message) {
            super(message);
        }
    }
}
