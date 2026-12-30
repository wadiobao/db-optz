package io.github.wadiobao.dboptz.mongo.rule;

import io.github.wadiobao.dboptz.kernel.api.OptzTenantContext;
import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.mongo.api.MongoConfig.TenantConfig;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationKind;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.MongoRuleContext;
import io.github.wadiobao.dboptz.mongo.api.MongoTenantMatchState;
import java.util.Objects;

/**
 * Fail-closed multi-tenant isolation and runtime Anti-IDOR guard for MongoDB collections.
 *
 * <p>Enforces conjunctive {@code tenantField} scoping on reads, updates, deletes, replaces,
 * counts, distincts, and aggregations (including {@code $lookup}/{@code $unionWith}/
 * {@code $graphLookup} targets), forbids tenant field tampering in updates and upserts, blocks
 * unscoped {@code estimatedDocumentCount()}, and verifies bound tenant values against
 * {@link OptzTenantContext} whenever active.
 *
 * @since 0.5.0
 */
public final class MongoTenantIsolationRule implements MongoRule {

    public static final String RULE_ID = "MONGO_GUARD_TENANT_ISOLATION";

    private final TenantConfig config;
    private final java.util.List<String> normalizedTenantCollections;
    private final java.util.List<String> normalizedExemptCollections;

    public MongoTenantIsolationRule(TenantConfig config) {
        this.config = Objects.requireNonNull(config, "config");
        this.normalizedTenantCollections = GlobMatcher.normalizePatterns(config.tenantCollections());
        this.normalizedExemptCollections = GlobMatcher.normalizePatterns(config.exemptCollections());
    }

    /** Returns the effective tenant configuration shared with {@link MongoTenantInsertRequiredRule}. */
    public TenantConfig config() {
        return config;
    }

    /** Tells whether {@code collection} is subject to tenant isolation under this rule's config. */
    public boolean isProtectedCollection(String collection) {
        if (collection == null || collection.isBlank()) {
            return false;
        }
        if (GlobMatcher.matchesNormalized(collection, normalizedExemptCollections)) {
            return false;
        }
        if (config.enforceAllCollections()) {
            return true;
        }
        return GlobMatcher.matchesNormalized(collection, normalizedTenantCollections);
    }

    @Override
    public String id() {
        return RULE_ID;
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.GUARD;
    }

    @Override
    public int order() {
        return 20;
    }

    @Override
    public RuleResult evaluate(MongoRuleContext context) {
        MongoOperationInfo op = context.operation();
        if (op.kind() == MongoOperationKind.RUN_COMMAND && op.rawCommandInfraSafe()) {
            return RuleResult.PASS;
        }
        if (op.kind() == MongoOperationKind.INSERT_ONE || op.kind() == MongoOperationKind.INSERT_MANY) {
            // Inserts are enforced by MongoTenantInsertRequiredRule.
            return RuleResult.PASS;
        }

        boolean primaryProtected = isProtectedCollection(op.collection());
        boolean touchesProtectedRef = false;
        for (String ref : op.referencedCollections()) {
            if (isProtectedCollection(ref)) {
                touchesProtectedRef = true;
                break;
            }
        }
        for (String target : op.writeTargetCollections()) {
            if (isProtectedCollection(target)) {
                touchesProtectedRef = true;
                break;
            }
        }
        // Fail closed on whole-cluster/whole-database change streams, DROP_DATABASE, or opaque bulkWrite commands.
        boolean anyTenantConfigured = config.enforceAllCollections() || !config.tenantCollections().isEmpty();
        if (anyTenantConfigured && (op.kind() == MongoOperationKind.DROP_DATABASE
                || (op.kind() == MongoOperationKind.RUN_COMMAND
                        && ("dropdatabase".equalsIgnoreCase(op.rawCommandName())
                                || "bulkwrite".equalsIgnoreCase(op.rawCommandName()))))) {
            return RuleResult.block(
                    "Cross-tenant unsafe operation (" + op.kind().name()
                            + (op.rawCommandName() != null ? ":" + op.rawCommandName() : "")
                            + ") is forbidden when multi-tenant isolation is enabled",
                    "Use per-collection tenant-scoped operations or audited @DbOptzBypass");
        }
        if (op.kind() == MongoOperationKind.WATCH
                && op.collection().isEmpty()
                && anyTenantConfigured) {
            return RuleResult.block(
                    "Unscoped database/cluster Change Stream watch() is forbidden when multi-tenant isolation is enabled",
                    "Watch a specific collection with a tenant-scoped $match pipeline or use audited @DbOptzBypass");
        }
        if (!primaryProtected && !touchesProtectedRef) {
            return RuleResult.PASS;
        }

        String field = config.tenantField();

        // 1. Fail closed when require-tenant-context=true and no OptzTenantContext is bound.
        if (config.requireTenantContext() && !OptzTenantContext.isActive()) {
            return RuleResult.block(
                    "Missing active OptzTenantContext on tenant-protected MongoDB collection '" + op.collection() + "'",
                    "Bind the authenticated tenant via OptzTenantContext.open(tenantId) before executing MongoDB queries");
        }

        // 2. Block destructive/cross-tenant writes targeting any protected collection ($out, $merge, renameCollection, createView).
        for (String target : op.writeTargetCollections()) {
            if (isProtectedCollection(target)) {
                return RuleResult.block(
                        "Cross-tenant write/DDL operation (" + op.kind().name()
                                + ") targeting protected collection '" + target + "' is forbidden",
                        "Use tenant-scoped CRUD operations instead of $out/$merge/renameCollection/createView");
            }
        }

        // 3. Block collection-level Change Streams on protected collections unless explicitly tenant-scoped.
        if (op.kind() == MongoOperationKind.WATCH && primaryProtected) {
            return RuleResult.block(
                    "Change Stream watch() on tenant-protected collection '" + op.collection()
                            + "' requires explicit audited @DbOptzBypass",
                    "Ensure change stream consumers isolate events strictly by '" + field + "'");
        }

        // 4. estimatedDocumentCount() always returns global cross-tenant totals.
        if (op.kind() == MongoOperationKind.ESTIMATED_COUNT && primaryProtected) {
            return RuleResult.block(
                    "Unscoped estimatedDocumentCount() is forbidden on tenant-protected collection '" + op.collection() + "'",
                    "Use countDocuments(Filters.eq(\"" + field + "\", currentTenant)) instead");
        }

        // 3. Block tenant field tampering on update / upsert / replace.
        if (primaryProtected && config.forbidTenantFieldUpdate() && op.tenantFieldTampered()) {
            return RuleResult.block(
                    "Cross-tenant field tampering blocked: operation modifies '" + field
                            + "' on collection '" + op.collection() + "'",
                    "Never mutate '" + field + "' inside update/upsert/replace statements");
        }

        // 4. Verify unscoped $lookup / $unionWith / $graphLookup against protected collections.
        for (String unscopedRef : op.unscopedReferencedCollections()) {
            if (isProtectedCollection(unscopedRef)) {
                return RuleResult.block(
                        "Cross-tenant aggregation stage references protected collection '" + unscopedRef
                                + "' without a leading tenant $match on '" + field + "'",
                        "Use pipeline $lookup/$unionWith with a leading $match on '" + field + "'");
            }
        }

        // 5. Verify primary collection conjunctive tenant filter + runtime Anti-IDOR match.
        if (primaryProtected) {
            MongoTenantMatchState state = op.tenantFilterState();
            if (state == MongoTenantMatchState.MISMATCHED) {
                return RuleResult.block(
                        "Potential horizontal IDOR blocked on MongoDB collection '" + op.collection()
                                + "': '" + field + "' filter value does not match active OptzTenantContext",
                        "Ensure filter '" + field + "' matches the authenticated tenant in OptzTenantContext");
            }
            if (state == MongoTenantMatchState.NONE) {
                return RuleResult.block(
                        "Missing conjunctive '" + field + "' filter on tenant-protected MongoDB collection '"
                                + op.collection() + "'",
                        "Add a top-level conjunctive equality predicate on '" + field
                                + "' (or leading $match stage for aggregations)");
            }
            if (state == MongoTenantMatchState.UNVERIFIABLE) {
                return RuleResult.block(
                        "Unverifiable '" + field + "' filter type/expression on MongoDB collection '"
                                + op.collection() + "'",
                        "Bind '" + field + "' with a concrete string, integer, or ObjectId value");
            }
            if (state == MongoTenantMatchState.MULTI_VALUE && !config.allowMultiTenantIn()) {
                return RuleResult.block(
                        "Multi-value $in on '" + field + "' is forbidden on collection '" + op.collection()
                                + "' (allow-multi-tenant-in=false)",
                        "Scope queries to a single '" + field + "' value");
            }
            if (state == MongoTenantMatchState.MULTI_VALUE && op.upsert() && !op.upsertSetsVerifiedTenant()) {
                return RuleResult.block(
                        "Upsert with multi-value $in on '" + field + "' on collection '" + op.collection()
                                + "' would insert a document missing '" + field + "'",
                        "Use a single-value equality predicate on '" + field + "' or set '" + field + "' in $setOnInsert");
            }
            if (config.verifyTenantContext() && OptzTenantContext.isActive()
                    && state == MongoTenantMatchState.PRESENT_UNVERIFIED) {
                return RuleResult.block(
                        "Could not verify '" + field + "' against active OptzTenantContext on collection '"
                                + op.collection() + "'",
                        "Ensure '" + field + "' is bound to a concrete scalar matching OptzTenantContext");
            }
        }

        return RuleResult.PASS;
    }
}
