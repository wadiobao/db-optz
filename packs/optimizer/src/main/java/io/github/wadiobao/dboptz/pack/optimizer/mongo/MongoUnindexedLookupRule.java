package io.github.wadiobao.dboptz.pack.optimizer.mongo;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.mongo.api.MongoLookupRef;
import io.github.wadiobao.dboptz.mongo.api.MongoOperationInfo;
import io.github.wadiobao.dboptz.mongo.api.MongoRule;
import io.github.wadiobao.dboptz.mongo.api.MongoRuleContext;

/**
 * Advises ensuring an index exists on {@code $lookup.foreignField} (whenever
 * {@code foreignField != "_id"}) because MongoDB executes a per-document lookup into the foreign
 * collection that degrades into repeated {@code COLLSCAN}s without an index on {@code foreignField}.
 *
 * <p>Never flags joins on {@code _id} (always indexed by MongoDB).
 *
 * @since 0.6.0
 */
public final class MongoUnindexedLookupRule implements MongoRule {

    public static final String RULE_ID = "MONGO_OPT_UNINDEXED_LOOKUP";

    @Override
    public String id() {
        return RULE_ID;
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.LINT;
    }

    @Override
    public int order() {
        return 210;
    }

    @Override
    public RuleResult evaluate(MongoRuleContext context) {
        MongoOperationInfo op = context.operation();
        if (!op.parsed() || op.lookupRefs().isEmpty()) {
            return RuleResult.pass();
        }
        for (MongoLookupRef ref : op.lookupRefs()) {
            if (ref.foreignField() != null
                    && !ref.foreignField().isBlank()
                    && !"_id".equals(ref.foreignField())) {
                String from = sanitize(ref.fromCollection() != null ? ref.fromCollection() : "<collection>");
                String foreign = sanitize(ref.foreignField());
                return RuleResult.report(
                        Severity.WARN,
                        "$lookup joins foreign collection '" + from + "' on non-_id field '" + foreign
                                + "' — verify an index exists on the foreign collection to avoid repeated COLLSCANs",
                        "Ensure index exists: db." + from + ".createIndex({ \"" + foreign + "\": 1 })");
            }
        }
        return RuleResult.pass();
    }

    static String sanitize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                StringBuilder sb = new StringBuilder(raw.length());
                sb.append(raw, 0, i);
                for (int j = i; j < raw.length(); j++) {
                    char ch = raw.charAt(j);
                    sb.append(ch >= 0x20 && ch != 0x7F ? ch : ' ');
                }
                return sb.toString();
            }
        }
        return raw;
    }
}
