package io.github.wadiobao.dboptz.pack.fintech.rule;

import io.github.wadiobao.dboptz.kernel.api.RuleCategory;
import io.github.wadiobao.dboptz.kernel.api.RuleResult;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.sql.api.RuleContext;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.StatementInfo;
import io.github.wadiobao.dboptz.sql.api.StatementKind;
import java.util.Collection;

/**
 * Mandatory compliance audit rule emitting an {@code AUDIT_PII_READ} event whenever an allowed
 * {@code SELECT} returns sensitive PII columns.
 *
 * <p>Because {@link io.github.wadiobao.dboptz.kernel.audit.AuditLogListener} forwards all
 * {@code AUDIT_*} findings unconditionally to SIEM JSON logs (bypassing log throttling and
 * severity cutoffs), authorized KYC/support PII reads always retain a complete audit trail.
 *
 * @since 0.5.0
 */
public final class PiiReadAuditRule implements SqlRule {

    private final PiiColumnAccessRule piiDetector;

    public PiiReadAuditRule(Collection<String> piiPatterns) {
        this.piiDetector = PiiColumnAccessRule.advisory(piiPatterns, true);
    }

    @Override
    public String id() {
        return "AUDIT_PII_READ";
    }

    @Override
    public RuleCategory category() {
        return RuleCategory.LINT;
    }

    @Override
    public int order() {
        return 145;
    }

    @Override
    public RuleResult detect(RuleContext context) {
        for (StatementInfo stmt : context.info().statements()) {
            if (stmt.kind() != StatementKind.SELECT) {
                continue;
            }
            RuleResult result = piiDetector.detect(context);
            if (result instanceof RuleResult.Detected detected) {
                return RuleResult.report(
                        Severity.INFO,
                        "PII read audit: " + detected.message(),
                        null);
            }
        }
        return RuleResult.pass();
    }
}
