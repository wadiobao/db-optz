package io.github.wadiobao.dboptz.mongo.api;

import io.github.wadiobao.dboptz.kernel.api.ParseStatus;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable, literal-free intermediate representation (IR) of an analyzed MongoDB operation.
 *
 * <p>Never stores raw BSON values, string literals, or PII — only structural flags, safe collection
 * and field names, numeric bounds ({@code limit}, {@code skip}), and the canonical SHA-256
 * {@link #shapeFingerprint()}.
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
        boolean rawCommandExecutionExplain) {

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
