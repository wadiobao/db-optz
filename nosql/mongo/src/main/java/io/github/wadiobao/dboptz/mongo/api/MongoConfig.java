package io.github.wadiobao.dboptz.mongo.api;

import java.util.List;
import java.util.Objects;

/**
 * Immutable configuration for the {@code db-optz-mongo} BSON analyzer, tenant isolation guard,
 * AI sandbox guard, N+1 detector, and async {@code QUERY_PLANNER} explain pipeline.
 *
 * @since 0.5.0
 */
public record MongoConfig(
        int maxBsonDepth,
        int maxBsonNodes,
        boolean readOnly,
        int largeSkipThreshold,
        int nPlusOneThreshold,
        TenantConfig tenant,
        AiSandboxConfig aiSandbox,
        MongoExplainConfig explain) {

    /** Default BSON recursion depth cap preventing stack overflow DoS. */
    public static final int DEFAULT_MAX_BSON_DEPTH = 32;
    /** Default BSON node traversal cap preventing CPU starvation DoS. */
    public static final int DEFAULT_MAX_BSON_NODES = 2_048;
    /** Default {@code .skip(N)} / {@code $skip} warning threshold. */
    public static final int DEFAULT_LARGE_SKIP = 1_000;
    /** Default N+1 repeated shape threshold per scope (0 disables N+1 detection). */
    public static final int DEFAULT_N_PLUS_ONE_THRESHOLD = 10;

    public MongoConfig {
        if (maxBsonDepth < 1) {
            throw new IllegalArgumentException("maxBsonDepth must be >= 1");
        }
        if (maxBsonNodes < 1) {
            throw new IllegalArgumentException("maxBsonNodes must be >= 1");
        }
        if (largeSkipThreshold < 0) {
            throw new IllegalArgumentException("largeSkipThreshold must be >= 0");
        }
        if (nPlusOneThreshold < 0) {
            throw new IllegalArgumentException("nPlusOneThreshold must be >= 0");
        }
        tenant = tenant == null ? TenantConfig.DISABLED : tenant;
        aiSandbox = aiSandbox == null ? AiSandboxConfig.DISABLED : aiSandbox;
        explain = explain == null ? MongoExplainConfig.DISABLED : explain;
    }

    /** Returns safe default configuration with core guards and linters enabled. */
    public static MongoConfig defaults() {
        return new MongoConfig(
                DEFAULT_MAX_BSON_DEPTH,
                DEFAULT_MAX_BSON_NODES,
                false,
                DEFAULT_LARGE_SKIP,
                DEFAULT_N_PLUS_ONE_THRESHOLD,
                TenantConfig.DISABLED,
                AiSandboxConfig.DISABLED,
                MongoExplainConfig.DISABLED);
    }

    /** Multi-tenant isolation and runtime Anti-IDOR verification configuration. */
    public record TenantConfig(
            boolean enabled,
            String tenantField,
            List<String> tenantCollections,
            List<String> exemptCollections,
            boolean enforceAllCollections,
            boolean forbidTenantFieldUpdate,
            boolean allowMultiTenantIn,
            boolean verifyTenantContext,
            boolean requireTenantContext,
            boolean requireInsertField) {

        /** Default tenant discriminator field name in MongoDB documents. */
        public static final String DEFAULT_TENANT_FIELD = "tenantId";

        public static final TenantConfig DISABLED = new TenantConfig(
                false, DEFAULT_TENANT_FIELD, List.of(), List.of(), false, true, true, true, false, true);

        public TenantConfig {
            tenantField = (tenantField == null || tenantField.isBlank()) ? DEFAULT_TENANT_FIELD : tenantField.trim();
            tenantCollections = tenantCollections == null ? List.of() : List.copyOf(tenantCollections);
            exemptCollections = exemptCollections == null ? List.of() : List.copyOf(exemptCollections);
        }
    }

    /** AI / Text-to-MQL read-only sandbox configuration. */
    public record AiSandboxConfig(
            boolean enabled,
            List<String> allowedCollections,
            List<String> deniedCollections,
            List<String> deniedFields,
            int maxRows,
            int maxSkip,
            int maxPipelineStages,
            int maxLookupStages) {

        public static final List<String> DEFAULT_DENIED_FIELDS =
                List.of("passwordHash", "password_hash", "*_secret", "*Secret", "*_token", "*Token");

        public static final AiSandboxConfig DISABLED = new AiSandboxConfig(
                false, List.of(), List.of(), DEFAULT_DENIED_FIELDS, 1_000, 10_000, 10, 3);

        public AiSandboxConfig {
            allowedCollections = allowedCollections == null ? List.of() : List.copyOf(allowedCollections);
            deniedCollections = deniedCollections == null ? List.of() : List.copyOf(deniedCollections);
            deniedFields = deniedFields == null ? List.of() : List.copyOf(deniedFields);
            if (maxRows < 1) {
                throw new IllegalArgumentException("maxRows must be >= 1");
            }
            if (maxSkip < 0) {
                throw new IllegalArgumentException("maxSkip must be >= 0");
            }
            if (maxPipelineStages < 1) {
                throw new IllegalArgumentException("maxPipelineStages must be >= 1");
            }
            if (maxLookupStages < 0) {
                throw new IllegalArgumentException("maxLookupStages must be >= 0");
            }
        }
    }

    /** Convenience copy updating {@link #tenant()}. */
    public MongoConfig withTenant(TenantConfig nextTenant) {
        return new MongoConfig(maxBsonDepth, maxBsonNodes, readOnly, largeSkipThreshold, nPlusOneThreshold,
                Objects.requireNonNull(nextTenant), aiSandbox, explain);
    }

    /** Convenience copy updating {@link #aiSandbox()}. */
    public MongoConfig withAiSandbox(AiSandboxConfig nextAiSandbox) {
        return new MongoConfig(maxBsonDepth, maxBsonNodes, readOnly, largeSkipThreshold, nPlusOneThreshold,
                tenant, Objects.requireNonNull(nextAiSandbox), explain);
    }

    /** Convenience copy updating {@link #readOnly()}. */
    public MongoConfig withReadOnly(boolean nextReadOnly) {
        return new MongoConfig(maxBsonDepth, maxBsonNodes, nextReadOnly, largeSkipThreshold, nPlusOneThreshold,
                tenant, aiSandbox, explain);
    }

    /** Convenience copy updating {@link #explain()}. */
    public MongoConfig withExplain(MongoExplainConfig nextExplain) {
        return new MongoConfig(maxBsonDepth, maxBsonNodes, readOnly, largeSkipThreshold, nPlusOneThreshold,
                tenant, aiSandbox, Objects.requireNonNull(nextExplain));
    }
}
