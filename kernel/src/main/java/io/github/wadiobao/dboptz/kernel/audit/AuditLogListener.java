package io.github.wadiobao.dboptz.kernel.audit;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.GuardListener;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import java.util.Objects;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Emits single-line structured JSON audit records for security findings across all database
 * engines (PostgreSQL, MySQL, MongoDB, Redis, etc.), suitable for banking/fintech SIEM ingestion.
 *
 * <p>Guarantees zero user literal leakage: only the SHA-256 fingerprint, engine tag, rule ID,
 * severity, mode, timestamp, and safe message are serialised. Dependency-free (no Jackson).
 *
 * @since 0.1.0
 */
public final class AuditLogListener implements GuardListener {

    private static final Logger AUDIT_LOG = LoggerFactory.getLogger("io.github.wadiobao.dboptz.audit");

    private final Severity minSeverity;
    private final Consumer<String> sink;

    public AuditLogListener() {
        this(Severity.ERROR, AUDIT_LOG::warn);
    }

    public AuditLogListener(Severity minSeverity) {
        this(minSeverity, AUDIT_LOG::warn);
    }

    public AuditLogListener(Severity minSeverity, Consumer<String> sink) {
        this.minSeverity = Objects.requireNonNull(minSeverity, "minSeverity");
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    @Override
    public void onFinding(Finding finding) {
        Objects.requireNonNull(finding, "finding");
        boolean alwaysAudit = "ENGINE_BYPASS".equals(finding.ruleId())
                || "ENGINE_CONTROL_CHANGE".equals(finding.ruleId())
                || finding.ruleId().startsWith("AUDIT_");
        if (!alwaysAudit && !finding.severity().isAtLeast(minSeverity)) {
            return;
        }
        sink.accept(formatJson(finding));
    }

    static String formatJson(Finding f) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"event\":\"DB_GUARD_AUDIT\"");
        sb.append(",\"engine\":\"");
        escapeJson(sb, f.engine());
        sb.append("\",\"timestamp\":\"");
        escapeJson(sb, f.at().toString());
        sb.append("\",\"ruleId\":\"");
        escapeJson(sb, f.ruleId());
        sb.append("\",\"severity\":\"");
        escapeJson(sb, f.severity().name());
        sb.append("\",\"mode\":\"");
        escapeJson(sb, f.mode().name());
        sb.append("\",\"statementId\":\"");
        escapeJson(sb, f.fingerprint());
        sb.append("\",\"message\":\"");
        escapeJson(sb, f.message());
        sb.append("\"}");
        return sb.toString();
    }

    private static void escapeJson(StringBuilder sb, String value) {
        if (value == null) {
            return;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20 || c == 0x7F || c == '\u2028' || c == '\u2029') {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
    }
}
