package io.github.wadiobao.dboptz.demo;

import io.github.wadiobao.dboptz.kernel.api.GuardViolation;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Per-request {@link ThreadLocal} recorder capturing MongoDB operations emitted during demo
 * scenarios in the same trace shape as {@link SqlTraceRecorder}, so the Execution Lab displays
 * SQL and MongoDB wire operations uniformly.
 */
@Component
public class MongoTraceRecorder {

    private static final ThreadLocal<List<Map<String, Object>>> ACTIVE_TRACE = new ThreadLocal<>();

    /** Begins collecting MongoDB operations for the active request thread. */
    public void beginCapture() {
        ACTIVE_TRACE.set(new ArrayList<>());
    }

    /** Stops collection and returns an immutable snapshot of captured MongoDB operations. */
    public List<Map<String, Object>> endCapture() {
        List<Map<String, Object>> list = ACTIVE_TRACE.get();
        ACTIVE_TRACE.remove();
        return list == null ? List.of() : List.copyOf(list);
    }

    /** Records a single MongoDB operation with elapsed latency and verdict. */
    public void record(
            String mqlPreview,
            String driverCall,
            Map<String, String> metadata,
            long startNanos,
            Throwable error) {
        List<Map<String, Object>> list = ACTIVE_TRACE.get();
        if (list == null) {
            return;
        }
        double elapsedMs = Math.round(((System.nanoTime() - startNanos) / 1_000_000.0) * 100.0) / 100.0;
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("index", list.size() + 1);
        entry.put("sql", mqlPreview);
        entry.put("jdbcCall", driverCall);
        entry.put("paramTypes", metadata == null ? Map.of() : new LinkedHashMap<>(metadata));
        entry.put("durationMs", elapsedMs);

        GuardViolation violation = findViolation(error);
        if (violation != null) {
            entry.put("verdict", "BLOCKED");
            entry.put("sqlState", "MONGO");
            entry.put("ruleId", violation.getRuleId());
            entry.put("statementId", violation.getStatementId());
            entry.put("message", error.getMessage());
        } else if (error != null) {
            entry.put("verdict", "DB_ERROR");
            entry.put("message", error.getMessage());
        } else {
            entry.put("verdict", "ALLOWED");
        }
        list.add(entry);
    }

    private static GuardViolation findViolation(Throwable t) {
        Throwable cur = t;
        int guard = 0;
        while (cur != null && guard++ < 16) {
            if (cur instanceof GuardViolation v) {
                return v;
            }
            cur = cur.getCause();
        }
        return null;
    }
}
