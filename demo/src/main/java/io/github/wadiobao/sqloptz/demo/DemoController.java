package io.github.wadiobao.sqloptz.demo;

import io.github.wadiobao.sqloptz.api.SqlGuardViolationException;
import io.github.wadiobao.sqloptz.api.metadata.SchemaMetadata;
import io.github.wadiobao.sqloptz.api.rewrite.RewriteOptions;
import io.github.wadiobao.sqloptz.api.rewrite.RewriteResult;
import io.github.wadiobao.sqloptz.engine.ModeResolver;
import io.github.wadiobao.sqloptz.engine.Outcome;
import io.github.wadiobao.sqloptz.engine.RuleEngine;
import io.github.wadiobao.sqloptz.engine.RuleRegistry;
import io.github.wadiobao.sqloptz.internal.parse.SqlParser;
import io.github.wadiobao.sqloptz.jdbc.metadata.JdbcMetadataExtractor;
import io.github.wadiobao.sqloptz.jdbc.proxy.SmartDataSourceProxy;
import io.github.wadiobao.sqloptz.rewrite.SafeSqlRewriter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Interactive REST API demonstrating {@code sql-optz} guards, fintech rules, lints, safe SQL
 * rewriting, async EXPLAIN, and Micrometer metrics against live PostgreSQL.
 */
@RestController
@RequestMapping("/demo")
public class DemoController {

    private final JdbcTemplate jdbc;
    private final DemoEventStore eventStore;
    private final MeterRegistry meterRegistry;
    private final SqlParser sqlParser;
    private final RuleRegistry ruleRegistry;
    private final ModeResolver modeResolver;
    private final SchemaMetadata schemaMetadata;
    private final SafeSqlRewriter rewriter = new SafeSqlRewriter();

    public DemoController(
            JdbcTemplate jdbc,
            DataSource dataSource,
            DemoEventStore eventStore,
            MeterRegistry meterRegistry,
            SqlParser sqlParser,
            RuleRegistry ruleRegistry,
            ModeResolver modeResolver) {
        this.jdbc = jdbc;
        this.eventStore = eventStore;
        this.meterRegistry = meterRegistry;
        this.sqlParser = sqlParser;
        this.ruleRegistry = ruleRegistry;
        this.modeResolver = modeResolver;
        DataSource raw = (dataSource instanceof SmartDataSourceProxy proxy) ? proxy.delegate() : dataSource;
        this.schemaMetadata = new JdbcMetadataExtractor(raw);
    }

    /** Safe query (explicit non-PII columns, sargable WHERE). */
    @GetMapping("/customers")
    public Map<String, Object> listCustomers() {
        String sql = "SELECT id, full_name, email FROM customers ORDER BY id LIMIT 20";
        List<Map<String, Object>> rows = jdbc.queryForList(sql);
        return Map.of("status", "ALLOWED", "sql", sql, "rows", rows);
    }

    /** Read append-only ledger entries. */
    @GetMapping("/ledger")
    public Map<String, Object> listLedger() {
        String sql = "SELECT id, account_id, amount_cents, entry_type, created_at FROM ledger_entries ORDER BY id DESC LIMIT 20";
        List<Map<String, Object>> rows = jdbc.queryForList(sql);
        return Map.of("status", "ALLOWED", "sql", sql, "rows", rows);
    }

    /** Triggers LINT_PII_COLUMN_ACCESS (advisory WARN). */
    @GetMapping("/pii")
    public Map<String, Object> exposePii() {
        String sql = "SELECT id, full_name, cccd FROM customers ORDER BY id";
        List<Map<String, Object>> rows = jdbc.queryForList(sql);
        return Map.of("status", "ALLOWED_WITH_WARNINGS", "sql", sql, "rows", rows);
    }

    /** Triggers LINT_FUNCTION_ON_INDEXED_COLUMN on indexed email column. */
    @GetMapping("/non-sargable")
    public Map<String, Object> nonSargableLookup() {
        String sql = "SELECT id, full_name FROM customers WHERE LOWER(email) = ?";
        List<Map<String, Object>> rows = jdbc.queryForList(sql, "a@example.com");
        return Map.of("status", "ALLOWED_WITH_WARNINGS", "sql", sql, "rows", rows);
    }

    /** Triggers LINT_LEADING_WILDCARD + LINT_LARGE_OFFSET via PreparedStatement ParamHints. */
    @GetMapping("/slow-search")
    public Map<String, Object> slowSearch() {
        String sql = "SELECT id, full_name FROM customers WHERE email LIKE ? ORDER BY id LIMIT ? OFFSET ?";
        List<Map<String, Object>> rows = jdbc.queryForList(sql, "%@example.com", 10, 2500L);
        return Map.of("status", "ALLOWED_WITH_WARNINGS", "sql", sql, "rows", rows);
    }

    /** Triggers async EXPLAIN (FORMAT JSON) Seq Scan on big_events (2,500 estimated rows). */
    @GetMapping("/seq-scan")
    public Map<String, Object> triggerSeqScan() {
        String sql = "SELECT id, category FROM big_events WHERE category <> 'archived'";
        List<Map<String, Object>> rows = jdbc.queryForList(sql);
        return Map.of("status", "ALLOWED_EXPLAIN_QUEUED", "sql", sql, "rowCount", rows.size());
    }

    /** Allowed append-only ledger insert. */
    @PostMapping("/ledger/append")
    public Map<String, Object> appendLedger() {
        String sql = "INSERT INTO ledger_entries (account_id, amount_cents, entry_type) VALUES (?, ?, ?)";
        jdbc.update(sql, 1001L, 10000L, "CREDIT");
        return Map.of("status", "ALLOWED", "sql", sql, "message", "Appended +10,000 cents to account 1001");
    }

    /** Blocked by GUARD_LEDGER_APPEND_ONLY (SQLState SO001) before reaching PostgreSQL. */
    @PostMapping("/ledger/tamper")
    public ResponseEntity<Map<String, Object>> tamperLedger() {
        String sql = "UPDATE ledger_entries SET amount_cents = 0 WHERE id = 1";
        return executeGuardedWrite(sql);
    }

    /** Blocked by GUARD_WRITE_WITHOUT_WHERE (SQLState SO001) including tautology WHERE 1 = 1. */
    @PostMapping("/delete-all")
    public ResponseEntity<Map<String, Object>> deleteWithoutWhere() {
        String sql = "DELETE FROM customers WHERE 1 = 1";
        return executeGuardedWrite(sql);
    }

    /** Blocked by GUARD_MULTI_STATEMENT (SQLState SO001). */
    @PostMapping("/multi-statement")
    public ResponseEntity<Map<String, Object>> multiStatementAttack() {
        String sql = "SELECT 1; DROP TABLE ledger_entries";
        return executeGuardedWrite(sql);
    }

    /**
     * Interactive SQL playground: evaluates any SQL through RuleEngine and previews SafeSqlRewriter
     * without mutating the database.
     */
    @PostMapping("/playground")
    public Map<String, Object> playground(@RequestBody Map<String, String> body) {
        String sql = body == null ? "" : body.getOrDefault("sql", "");
        RuleEngine previewEngine = new RuleEngine(
                sqlParser, ruleRegistry, modeResolver, Clock.systemUTC(), false, schemaMetadata);
        Outcome outcome = previewEngine.evaluate(sql);
        RewriteResult rewrite = rewriter.rewrite(sql, schemaMetadata, RewriteOptions.allSafe());

        List<Map<String, Object>> findings = outcome.findings().stream()
                .map(f -> Map.<String, Object>of(
                        "ruleId", f.ruleId(),
                        "severity", f.severity().name(),
                        "mode", f.mode().name(),
                        "message", f.message(),
                        "suggestion", f.suggestion() == null ? "" : f.suggestion()
                ))
                .toList();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("allowed", outcome.allowed());
        if (!outcome.allowed() && outcome.violation() != null) {
            response.put("sqlState", outcome.violation().getSQLState());
            response.put("blockingRule", outcome.violation().getRuleId());
            response.put("error", outcome.violation().getMessage());
        }
        response.put("findings", findings);
        response.put("rewritten", rewrite.rewritten());
        response.put("rewrittenSql", rewrite.sql());
        response.put("appliedRewrites", rewrite.appliedRewrites());
        response.put("rewriteSkippedReason", rewrite.skippedReason());
        return response;
    }

    /** Returns recent live findings and structured JSON audit logs. */
    @GetMapping("/events")
    public Map<String, Object> events() {
        return Map.of(
                "findings", eventStore.recentFindings(),
                "auditLogs", eventStore.recentAuditLogs()
        );
    }

    /** Clears the in-memory UI telemetry buffer. */
    @DeleteMapping("/events")
    public Map<String, Object> clearEvents() {
        eventStore.clear();
        return Map.of("cleared", true);
    }

    /** Aggregated Micrometer telemetry for the dashboard. */
    @GetMapping("/metrics")
    public Map<String, Object> metrics() {
        double allowed = counterSum("sqloptz.evaluations.total", "outcome", "allowed");
        double blocked = counterSum("sqloptz.evaluations.total", "outcome", "blocked");
        double explainSubmitted = counterSum("sqloptz.explain.total", "result", "submitted");
        double explainSeqScan = counterSum("sqloptz.explain.total", "result", "seq_scan");
        double cacheHits = functionCounter("sqloptz.parser.cache.hits");
        double cacheMisses = functionCounter("sqloptz.parser.cache.misses");

        Map<String, Double> findingsByRule = new LinkedHashMap<>();
        for (Counter c : meterRegistry.find("sqloptz.findings.total").counters()) {
            String rule = c.getId().getTag("rule");
            if (rule != null) {
                findingsByRule.merge(rule, c.count(), Double::sum);
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("allowed", (long) allowed);
        result.put("blocked", (long) blocked);
        result.put("explainSubmitted", (long) explainSubmitted);
        result.put("explainSeqScans", (long) explainSeqScan);
        result.put("parserCacheHits", (long) cacheHits);
        result.put("parserCacheMisses", (long) cacheMisses);
        result.put("findingsByRule", findingsByRule);
        return result;
    }

    private ResponseEntity<Map<String, Object>> executeGuardedWrite(String sql) {
        try {
            jdbc.update(sql);
            return ResponseEntity.ok(Map.of("status", "UNEXPECTEDLY_ALLOWED", "sql", sql));
        } catch (DataAccessException ex) {
            Throwable root = ex.getRootCause();
            if (root instanceof SqlGuardViolationException v) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                        "status", "BLOCKED",
                        "sql", sql,
                        "sqlState", v.getSQLState(),
                        "ruleId", v.getRuleId(),
                        "statementId", v.getStatementId(),
                        "message", v.getMessage()
                ));
            }
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                    "status", "ERROR",
                    "sql", sql,
                    "message", ex.getMessage()
            ));
        }
    }

    private double counterSum(String name, String tagKey, String tagVal) {
        Counter c = meterRegistry.find(name).tag(tagKey, tagVal).counter();
        return c == null ? 0.0 : c.count();
    }

    private double functionCounter(String name) {
        FunctionCounter fc = meterRegistry.find(name).functionCounter();
        return fc == null ? 0.0 : fc.count();
    }
}
