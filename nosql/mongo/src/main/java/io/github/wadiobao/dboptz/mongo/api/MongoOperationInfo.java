package io.github.wadiobao.dboptz.mongo.api;

import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable, literal-free intermediate representation (IR) of an analyzed MongoDB operation.
 *
 * <p>Never stores raw BSON values, string literals, or PII — only structural flags, safe collection
 * and field names, numeric bounds ({@code limit}, {@code skip}), ESR filter/sort metadata, and the
 * canonical SHA-256 {@link #shapeFingerprint()}.
 *
 * @since 0.5.0
 */
public record MongoOperationInfo(
        MongoOperationKind kind,
        String database,
        String collection,
        String shapeFingerprint,
        ParseStatus parseStatus,
        String parseError,
        boolean effectivelyEmptyFilter,
        boolean serverJsDetected,
        String serverJsReason,
        boolean unanchoredRegexDetected,
        String unanchoredRegexReason,
        Integer limit,
        Integer skip,
        boolean hasCollation,
        int pipelineStageCount,
        int lookupStageCount,
        boolean hasWritePipelineStage,
        boolean hasOutStage,
        boolean hasAdminPipelineStage,
        boolean hasDocumentsStage,
        Set<String> referencedCollections,
        Set<String> unscopedReferencedCollections,
        Set<String> writeTargetCollections,
        MongoTenantMatchState tenantFilterState,
        MongoTenantMatchState tenantInsertState,
        boolean tenantFieldTampered,
        boolean upsert,
        boolean upsertSetsVerifiedTenant,
        boolean hasExplicitProjection,
        boolean isInclusionProjection,
        Set<String> projectedFields,
        Set<String> excludedFields,
        Set<String> referencedFields,
        String rawCommandName,
        boolean rawCommandWrite,
        boolean rawCommandInfraSafe,
        boolean rawCommandExecutionExplain,
        int optimizerFlags,
        Set<String> equalityFilterFields,
        Set<String> rangeFilterFields,
        Set<String> negativeFilterFields,
        List<MongoSortField> sortFields,
        List<MongoLookupRef> lookupRefs) {

    /** Bitflag: operation specifies a sort ({@code FindIterable.sort} or pipeline {@code $sort}). */
    public static final int FLAG_HAS_SORT = 1 << 0;
    /** Bitflag: pipeline includes {@code $lookup} or {@code $graphLookup}. */
    public static final int FLAG_HAS_LOOKUP = 1 << 1;
    /** Bitflag: pipeline includes {@code $unwind}. */
    public static final int FLAG_HAS_UNWIND = 1 << 2;
    /** Bitflag: pipeline includes {@code $facet}. */
    public static final int FLAG_HAS_FACET = 1 << 3;
    /** Bitflag: operation uses {@code $text}, {@code $geoNear}, or geospatial operators. */
    public static final int FLAG_HAS_TEXT_OR_GEO = 1 << 4;
    /** Bitflag: projection explicitly requested {@code _id: 1} / {@code _id: true}. */
    public static final int FLAG_EXPLICIT_ID_INCLUDE = 1 << 5;
    /** Bitflag: projection explicitly excluded {@code _id: 0} / {@code _id: false}. */
    public static final int FLAG_EXPLICIT_ID_EXCLUDE = 1 << 6;
    /** Bitflag: pipeline-only {@code $lookup} (without {@code foreignField}) lacks a leading {@code $match}. */
    public static final int FLAG_PIPELINE_LOOKUP_NO_MATCH = 1 << 7;
    /** Bitflag: {@code $facet} appears with no prior {@code $match}/{@code $geoNear}/{@code $search}. */
    public static final int FLAG_FACET_NO_PRIOR_MATCH = 1 << 8;
    /** Bitflag: {@code $match} targeting root fields appears after {@code $lookup}/{@code $unwind}/{@code $group}. */
    public static final int FLAG_LATE_MATCH_AFTER_LOOKUP_OR_UNWIND = 1 << 9;
    /** Bitflag: {@code $project} appears after {@code $lookup} with no prior {@code $project}. */
    public static final int FLAG_LATE_PROJECT_AFTER_LOOKUP = 1 << 10;
    /** Bitflag: projection contains a computed expression (e.g. {@code { a: "$b" }} or {@code $add}) rather than pure {@code 1}/{@code true} field inclusions. */
    public static final int FLAG_PROJECTION_HAS_COMPUTED_EXPR = 1 << 11;

    public MongoOperationInfo {
        Objects.requireNonNull(kind, "kind");
        database = database == null ? "" : database;
        collection = collection == null ? "" : collection;
        Objects.requireNonNull(shapeFingerprint, "shapeFingerprint");
        Objects.requireNonNull(parseStatus, "parseStatus");
        referencedCollections = referencedCollections == null ? Set.of() : Set.copyOf(referencedCollections);
        unscopedReferencedCollections = unscopedReferencedCollections == null
                ? Set.of() : Set.copyOf(unscopedReferencedCollections);
        writeTargetCollections = writeTargetCollections == null ? Set.of() : Set.copyOf(writeTargetCollections);
        tenantFilterState = tenantFilterState == null ? MongoTenantMatchState.NONE : tenantFilterState;
        tenantInsertState = tenantInsertState == null ? MongoTenantMatchState.NONE : tenantInsertState;
        projectedFields = projectedFields == null ? Set.of() : Set.copyOf(projectedFields);
        excludedFields = excludedFields == null ? Set.of() : Set.copyOf(excludedFields);
        referencedFields = referencedFields == null ? Set.of() : Set.copyOf(referencedFields);
        equalityFilterFields = equalityFilterFields == null || equalityFilterFields.isEmpty()
                ? Set.of() : Set.copyOf(equalityFilterFields);
        rangeFilterFields = rangeFilterFields == null || rangeFilterFields.isEmpty()
                ? Set.of() : Set.copyOf(rangeFilterFields);
        negativeFilterFields = negativeFilterFields == null || negativeFilterFields.isEmpty()
                ? Set.of() : Set.copyOf(negativeFilterFields);
        sortFields = sortFields == null || sortFields.isEmpty() ? List.of() : List.copyOf(sortFields);
        lookupRefs = lookupRefs == null || lookupRefs.isEmpty() ? List.of() : List.copyOf(lookupRefs);
    }

    /** Backward-compatible 37-arg constructor (v0.5.0). */
    public MongoOperationInfo(
            MongoOperationKind kind,
            String database,
            String collection,
            String shapeFingerprint,
            ParseStatus parseStatus,
            String parseError,
            boolean effectivelyEmptyFilter,
            boolean serverJsDetected,
            String serverJsReason,
            boolean unanchoredRegexDetected,
            String unanchoredRegexReason,
            Integer limit,
            Integer skip,
            boolean hasCollation,
            int pipelineStageCount,
            int lookupStageCount,
            boolean hasWritePipelineStage,
            boolean hasOutStage,
            boolean hasAdminPipelineStage,
            boolean hasDocumentsStage,
            Set<String> referencedCollections,
            Set<String> unscopedReferencedCollections,
            Set<String> writeTargetCollections,
            MongoTenantMatchState tenantFilterState,
            MongoTenantMatchState tenantInsertState,
            boolean tenantFieldTampered,
            boolean upsert,
            boolean upsertSetsVerifiedTenant,
            boolean hasExplicitProjection,
            boolean isInclusionProjection,
            Set<String> projectedFields,
            Set<String> excludedFields,
            Set<String> referencedFields,
            String rawCommandName,
            boolean rawCommandWrite,
            boolean rawCommandInfraSafe,
            boolean rawCommandExecutionExplain) {
        this(kind, database, collection, shapeFingerprint, parseStatus, parseError,
                effectivelyEmptyFilter, serverJsDetected, serverJsReason,
                unanchoredRegexDetected, unanchoredRegexReason, limit, skip, hasCollation,
                pipelineStageCount, lookupStageCount, hasWritePipelineStage, hasOutStage,
                hasAdminPipelineStage, hasDocumentsStage, referencedCollections,
                unscopedReferencedCollections, writeTargetCollections, tenantFilterState,
                tenantInsertState, tenantFieldTampered, upsert, upsertSetsVerifiedTenant,
                hasExplicitProjection, isInclusionProjection, projectedFields, excludedFields,
                referencedFields, rawCommandName, rawCommandWrite, rawCommandInfraSafe,
                rawCommandExecutionExplain, 0, Set.of(), Set.of(), Set.of(), List.of(), List.of());
    }

    /** Returns {@code true} when all bits in {@code flag} are set on {@link #optimizerFlags()}. */
    public boolean hasOptimizerFlag(int flag) {
        return (optimizerFlags & flag) == flag;
    }

    /** Returns {@code true} when BSON analysis completed within complexity limits. */
    public boolean parsed() {
        return parseStatus == ParseStatus.OK;
    }

    /** Returns {@code true} if this operation mutates data or schema (including {@code $out}/{@code $merge} and write {@code runCommand}). */
    public boolean isEffectiveWrite() {
        return kind.isWriteOperation() || hasWritePipelineStage || rawCommandWrite;
    }
}
