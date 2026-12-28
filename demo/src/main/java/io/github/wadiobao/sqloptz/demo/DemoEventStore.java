package io.github.wadiobao.sqloptz.demo;

import io.github.wadiobao.sqloptz.api.Finding;
import io.github.wadiobao.sqloptz.api.Severity;
import io.github.wadiobao.sqloptz.api.SqlGuardListener;
import io.github.wadiobao.sqloptz.audit.AuditLogListener;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * In-memory ring buffer capturing recent {@code sql-optz} findings and structured JSON audit
 * records so the demo frontend can display live security and lint telemetry.
 */
@Component
public class DemoEventStore implements SqlGuardListener {

    private static final int MAX_EVENTS = 60;

    private final Deque<Map<String, Object>> findings = new ArrayDeque<>();
    private final Deque<String> auditLines = new ArrayDeque<>();
    private final AuditLogListener auditFormatter = new AuditLogListener(Severity.WARN, this::recordAuditLine);

    @Override
    public synchronized void onFinding(Finding finding) {
        findings.addFirst(Map.of(
                "ruleId", finding.ruleId(),
                "severity", finding.severity().name(),
                "mode", finding.mode().name(),
                "statementId", finding.fingerprint(),
                "message", finding.message(),
                "suggestion", finding.suggestion() == null ? "" : finding.suggestion(),
                "at", finding.at().toString()
        ));
        while (findings.size() > MAX_EVENTS) {
            findings.removeLast();
        }
        auditFormatter.onFinding(finding);
    }

    private void recordAuditLine(String jsonLine) {
        auditLines.addFirst(jsonLine);
        while (auditLines.size() > MAX_EVENTS) {
            auditLines.removeLast();
        }
    }

    public synchronized List<Map<String, Object>> recentFindings() {
        return new ArrayList<>(findings);
    }

    public synchronized List<String> recentAuditLogs() {
        return new ArrayList<>(auditLines);
    }

    public synchronized void clear() {
        findings.clear();
        auditLines.clear();
    }
}
