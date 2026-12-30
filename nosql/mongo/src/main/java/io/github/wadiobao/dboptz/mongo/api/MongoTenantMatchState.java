package io.github.wadiobao.dboptz.mongo.api;

/**
 * Literal-free verification state of a MongoDB tenant field predicate or inserted document value.
 *
 * <p>Because raw tenant values are compared in-place inside {@code BsonAnalyzer} against
 * {@code OptzTenantContext.currentTenant()}, no user business value is ever retained in
 * {@link MongoOperationInfo} or logs.
 *
 * @since 0.5.0
 */
public enum MongoTenantMatchState {

    /** No valid conjunctive tenant predicate or tenant document field was present. */
    NONE,

    /** Conjunctive single-value (or all-matching {@code $in}) tenant value matched {@code OptzTenantContext}. */
    MATCHED,

    /** Bound tenant value did not match the active {@code OptzTenantContext} (horizontal IDOR attempt). */
    MISMATCHED,

    /** Valid conjunctive single-value tenant field was present, and no {@code OptzTenantContext} was active. */
    PRESENT_UNVERIFIED,

    /** Valid conjunctive multi-value {@code $in} predicate was present (subject to {@code allowMultiTenantIn}). */
    MULTI_VALUE,

    /** Tenant field was present via an unverifiable or unsupported BSON expression/type (fail closed when verifying). */
    UNVERIFIABLE
}
