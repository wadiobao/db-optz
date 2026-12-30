package io.github.wadiobao.dboptz.pack.saas.mongo;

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
 * Fail-closed guard requiring every inserted or replaced document in a tenant-protected MongoDB
 * collection to include a non-null {@code tenantField} matching {@link OptzTenantContext} when
 * active.
 *
 * @since 0.5.0
 */
public final class MongoTenantInsertRequiredRule implements MongoRule {

    public static final String RULE_ID = "MONGO_GUARD_TENANT_INSERT_REQUIRED";

    private final MongoTenantIsolationRule isolationRule;

    public MongoTenantInsertRequiredRule(MongoTenantIsolationRule isolationRule) {
        this.isolationRule = Objects.requireNonNull(isolationRule, "isolationRule");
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
        return 21;
    }

    @Override
    public RuleResult evaluate(MongoRuleContext context) {
        MongoOperationInfo op = context.operation();
        boolean isInsertLike = op.kind() == MongoOperationKind.INSERT_ONE
                || op.kind() == MongoOperationKind.INSERT_MANY
                || op.kind() == MongoOperationKind.REPLACE_ONE
                || op.kind() == MongoOperationKind.FIND_ONE_AND_REPLACE
                || (op.kind() == MongoOperationKind.RUN_COMMAND && "insert".equalsIgnoreCase(op.rawCommandName()));
        if (!isInsertLike || !isolationRule.isProtectedCollection(op.collection())) {
            return RuleResult.PASS;
        }

        TenantConfig cfg = isolationRule.config();
        String field = cfg.tenantField();
        if (cfg.requireTenantContext() && !OptzTenantContext.isActive()) {
            return RuleResult.block(
                    "Missing active OptzTenantContext on tenant-protected MongoDB insert into '" + op.collection() + "'",
                    "Bind the authenticated tenant via OptzTenantContext.open(tenantId) before writing");
        }

        MongoTenantMatchState state = op.tenantInsertState();
        if (state == MongoTenantMatchState.MISMATCHED) {
            return RuleResult.block(
                    "Potential cross-tenant IDOR insert blocked on collection '" + op.collection()
                            + "': document '" + field + "' does not match active OptzTenantContext",
                    "Ensure every inserted document carries the authenticated tenant in '" + field + "'");
        }
        if (state == MongoTenantMatchState.NONE) {
            return RuleResult.block(
                    "Inserted document is missing required non-null '" + field + "' on collection '"
                            + op.collection() + "'",
                    "Populate '" + field + "' on every inserted/replaced document");
        }
        if (state == MongoTenantMatchState.UNVERIFIABLE) {
            return RuleResult.block(
                    "Could not inspect or verify '" + field + "' on inserted document for collection '"
                            + op.collection() + "'",
                    "Ensure the document codec exposes '" + field + "' as a concrete scalar");
        }
        return RuleResult.PASS;
    }
}
