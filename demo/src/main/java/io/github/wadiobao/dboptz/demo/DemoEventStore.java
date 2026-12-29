package io.github.wadiobao.dboptz.demo;

import io.github.wadiobao.dboptz.kernel.api.Finding;
import io.github.wadiobao.dboptz.kernel.api.Severity;
import io.github.wadiobao.dboptz.kernel.api.GuardListener;
import io.github.wadiobao.dboptz.kernel.audit.AuditLogListener;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * In-memory ring buffer + per-request ThreadLocal collector capturing {@code sql-optz} findings
 * and zero-literal SIEM JSON audit records for the demo workbench.
 */
@Component
public class DemoEventStore implements GuardListener {

    private static final int MAX_EVENTS = 80;
    private static final ThreadLocal<List<Map<String, Object>>> REQUEST_FINDINGS = new ThreadLocal<>();
    private static final ThreadLocal<List<String>> REQUEST_AUDITS = new ThreadLocal<>();

    private final Deque<Map<String, Object>> findings = new ArrayDeque<>();
    private final Deque<String> auditLines = new ArrayDeque<>();
    private final AuditLogListener auditFormatter = new AuditLogListener(Severity.INFO, this::recordAuditLine);

    /** Begins collecting findings and audit lines emitted during the current scenario execution. */
    public void beginRequestCapture() {
        REQUEST_FINDINGS.set(new ArrayList<>());
        REQUEST_AUDITS.set(new ArrayList<>());
    }

    /** Finishes per-request capture and returns the captured findings and SIEM JSON lines. */
    public CapturedEvents endRequestCapture() {
        List<Map<String, Object>> reqFindings = REQUEST_FINDINGS.get();
        List<String> reqAudits = REQUEST_AUDITS.get();
        REQUEST_FINDINGS.remove();
        REQUEST_AUDITS.remove();
        return new CapturedEvents(
                reqFindings == null ? List.of() : List.copyOf(reqFindings),
                reqAudits == null ? List.of() : List.copyOf(reqAudits));
    }

    @Override
    public synchronized void onFinding(Finding finding) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("ruleId", finding.ruleId());
        record.put("severity", finding.severity().name());
        record.put("mode", finding.mode().name());
        record.put("statementId", finding.fingerprint());
        record.put("message", finding.message());
        record.put("suggestion", finding.suggestion() == null ? "" : finding.suggestion());
        record.put("at", finding.at().toString());

        findings.addFirst(record);
        while (findings.size() > MAX_EVENTS) {
            findings.removeLast();
        }
        List<Map<String, Object>> reqList = REQUEST_FINDINGS.get();
        if (reqList != null) {
            reqList.add(record);
        }
        auditFormatter.onFinding(finding);
    }

    private void recordAuditLine(String jsonLine) {
        auditLines.addFirst(jsonLine);
        while (auditLines.size() > MAX_EVENTS) {
            auditLines.removeLast();
        }
        List<String> reqAuditList = REQUEST_AUDITS.get();
        if (reqAuditList != null) {
            reqAuditList.add(jsonLine);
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

    public record CapturedEvents(List<Map<String, Object>> findings, List<String> auditLogs) {
    }
}
