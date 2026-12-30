package io.github.wadiobao.dboptz.demo;

import io.github.wadiobao.dboptz.jdbc.metadata.JdbcMetadataExtractor;
import io.github.wadiobao.dboptz.kernel.api.GuardViolation;
import io.github.wadiobao.dboptz.kernel.api.Mode;
import io.github.wadiobao.dboptz.kernel.api.OptzRule;
import io.github.wadiobao.dboptz.kernel.api.OptzTenantContext;
import io.github.wadiobao.dboptz.kernel.engine.ModeResolver;
import io.github.wadiobao.dboptz.kernel.engine.RuntimeControl;
import io.github.wadiobao.dboptz.mongo.engine.MongoOperationTracker;
import io.github.wadiobao.dboptz.mongo.engine.MongoRuleRegistry;
import io.github.wadiobao.dboptz.mongo.explain.MongoAsyncExplainAnalyzer;
import io.github.wadiobao.dboptz.spring.DbOptzProperties;
import io.github.wadiobao.dboptz.sql.api.SqlGuardViolationException;
import io.github.wadiobao.dboptz.sql.api.SqlRule;
import io.github.wadiobao.dboptz.sql.api.metadata.SchemaMetadata;
import io.github.wadiobao.dboptz.sql.api.parse.SqlStatementParser;
import io.github.wadiobao.dboptz.sql.api.rewrite.RewriteOptions;
import io.github.wadiobao.dboptz.sql.api.rewrite.RewriteResult;
import io.github.wadiobao.dboptz.sql.engine.Outcome;
import io.github.wadiobao.dboptz.sql.engine.RuleEngine;
import io.github.wadiobao.dboptz.sql.engine.RuleRegistry;
import io.github.wadiobao.dboptz.sql.rewrite.SafeSqlRewriter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST API powering the polyglot {@code db-optz} interactive workbench: real PostgreSQL
 * (Hibernate / Spring Data JPA / Native SQL / Raw JDBC) and MongoDB 7 scenario execution with
 * interactive {@link OptzTenantContext} Anti-IDOR switching, live schema introspection, unified
 * SQL + MongoDB {@link RuntimeControl} matrix, SQL playground/rewriter, and Micrometer telemetry.
 */
@RestController
@RequestMapping("/demo")
public class DemoController {

    private final DemoScenarioService scenarioService;
    private final DemoSchemaInspector schemaInspector;
    private final DemoMongoSchemaInspector mongoSchemaInspector;
    private final SqlTraceRecorder sqlTraceRecorder;
    private final MongoTraceRecorder mongoTraceRecorder;
    private final DemoEventStore eventStore;
    private final MeterRegistry meterRegistry;
    private final SqlStatementParser sqlParser;
    private final RuleRegistry ruleRegistry;
    private final ObjectProvider<MongoRuleRegistry> mongoRuleRegistryProvider;
    private final ModeResolver modeResolver;
    private final RuntimeControl runtimeControl;
    private final DbOptzProperties properties;
    private final SchemaMetadata schemaMetadata;
    private final SafeSqlRewriter rewriter = new SafeSqlRewriter();
    private final String rawApplicationYaml;

    public DemoController(
            DemoScenarioService scenarioService,
            DemoSchemaInspector schemaInspector,
            DemoMongoSchemaInspector mongoSchemaInspector,
            SqlTraceRecorder sqlTraceRecorder,
            MongoTraceRecorder mongoTraceRecorder,
            DataSource dataSource,
            DemoEventStore eventStore,
            MeterRegistry meterRegistry,
            SqlStatementParser sqlParser,
            RuleRegistry ruleRegistry,
            ObjectProvider<MongoRuleRegistry> mongoRuleRegistryProvider,
            ModeResolver modeResolver,
            RuntimeControl runtimeControl,
            DbOptzProperties properties) {
        this.scenarioService = scenarioService;
        this.schemaInspector = schemaInspector;
        this.mongoSchemaInspector = mongoSchemaInspector;
        this.sqlTraceRecorder = sqlTraceRecorder;
        this.mongoTraceRecorder = mongoTraceRecorder;
        this.eventStore = eventStore;
        this.meterRegistry = meterRegistry;
        this.sqlParser = sqlParser;
        this.ruleRegistry = ruleRegistry;
        this.mongoRuleRegistryProvider = mongoRuleRegistryProvider;
        this.modeResolver = modeResolver;
        this.runtimeControl = runtimeControl;
        this.properties = properties;
        this.schemaMetadata = new JdbcMetadataExtractor(SqlTraceRecorder.unwrapRaw(dataSource));
        this.rawApplicationYaml = loadRawYaml();
    }

    /** Lists all 20 real scenarios across PostgreSQL (4 Java layers) and MongoDB (NoSQL). */
    @GetMapping("/scenarios")
    public Map<String, Object> listScenarios() {
        return Map.of("scenarios", scenarioService.scenarioCatalog());
    }

    /**
     * Executes one scenario through the full SQL or MongoDB proxy stack, optionally binding an
     * active {@link OptzTenantContext} for live Anti-IDOR verification.
     */
    @PostMapping("/scenarios/{id}")
    public ResponseEntity<Map<String, Object>> executeScenario(
            @PathVariable String id,
            @RequestParam(name = "activeTenant", required = false) String activeTenant) {
        Map<String, Object> meta = scenarioService.scenarioCatalog().stream()
                .filter(s -> id.equals(s.get("id")))
                .findFirst()
                .orElse(null);
        if (meta == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "Unknown scenario: " + id));
        }

        String normalizedTenant = normalizeTenantParam(activeTenant);
        sqlTraceRecorder.beginCapture();
        mongoTraceRecorder.beginCapture();
        eventStore.beginRequestCapture();
        long startNanos = System.nanoTime();
        DemoScenarioService.ExecutionSummary summary = null;
        Throwable failure = null;
        try {
            if (normalizedTenant != null) {
                try (OptzTenantContext.Scope ignored = OptzTenantContext.open(normalizedTenant)) {
                    summary = scenarioService.runScenario(id);
                }
            } else {
                summary = scenarioService.runScenario(id);
            }
        } catch (Throwable ex) {
            failure = ex;
        }
        double totalMs = Math.round(((System.nanoTime() - startNanos) / 1_000_000.0) * 100.0) / 100.0;
        List<Map<String, Object>> capturedSql = sqlTraceRecorder.endCapture();
        List<Map<String, Object>> capturedMongo = mongoTraceRecorder.endCapture();
        List<Map<String, Object>> capturedAll = capturedMongo.isEmpty() ? capturedSql : capturedMongo;
        DemoEventStore.CapturedEvents capturedEvents = eventStore.endRequestCapture();

        GuardViolation violation = findViolation(failure);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scenario", meta);
        body.put("engine", meta.getOrDefault("engine", "postgresql"));
        body.put("activeTenant", normalizedTenant);
        body.put("totalMs", totalMs);
        body.put("capturedQueries", capturedAll);
        body.put("queryCount", capturedAll.size());
        body.put("findings", capturedEvents.findings());
        body.put("auditLogs", capturedEvents.auditLogs());
        body.put("runtimeState", Map.of(
                "enabled", runtimeControl.isEnabled(),
                "dryRun", runtimeControl.isDryRun()));

        if (violation != null) {
            body.put("status", "BLOCKED");
            body.put("sqlState", violation instanceof SqlGuardViolationException sqlEx
                    ? sqlEx.getSQLState()
                    : "MONGO");
            body.put("blockingRule", violation.getRuleId());
            body.put("statementId", violation.getStatementId());
            body.put("error", ((Throwable) violation).getMessage());
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(body);
        }
        if (failure != null) {
            body.put("status", "ERROR");
            body.put("error", failure.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
        }

        boolean hasFindings = !capturedEvents.findings().isEmpty();
        body.put("status", hasFindings ? "ALLOWED_WITH_FINDINGS" : "ALLOWED");
        body.put("rowCount", summary.rowCount());
        body.put("rowsPreview", summary.rowsPreview());
        body.put("note", summary.note());
        return ResponseEntity.ok(body);
    }

    /** Live polyglot introspection: PostgreSQL pg_catalog tables + MongoDB 7 collections & indexes. */
    @GetMapping("/schema")
    public Map<String, Object> inspectSchema() throws Exception {
        Map<String, Object> result = new LinkedHashMap<>(schemaInspector.inspectSchema());
        result.put("mongo", mongoSchemaInspector.inspectMongoSchema());
        return result;
    }

    /** Returns raw application.yml and the unified live SQL + MongoDB rule matrix. */
    @GetMapping("/config")
    public Map<String, Object> inspectConfig() {
        List<Map<String, Object>> rules = new ArrayList<>();
        for (SqlRule rule : ruleRegistry.rules()) {
            Mode configuredMode = modeResolver.modeOf(rule);
            Mode effectiveMode = runtimeControl.effectiveMode(rule, modeResolver);
            rules.add(ruleRow(rule.id(), rule.category().name(), rule.order(),
                    configuredMode, effectiveMode, inferSource(rule.id()), "postgresql"));
        }
        for (String lifecycleId : List.of("LINT_N_PLUS_ONE", "GUARD_LONG_TRANSACTION")) {
            Mode configuredMode = modeResolver.modeOfId(lifecycleId);
            Mode override = runtimeControl.overrideFor(lifecycleId);
            Mode effectiveMode = override != null ? override : configuredMode;
            rules.add(ruleRow(lifecycleId, lifecycleId.startsWith("GUARD_") ? "GUARD" : "LINT",
                    900, configuredMode, effectiveMode, "JDBC Lifecycle", "postgresql"));
        }

        MongoRuleRegistry mongoRegistry = mongoRuleRegistryProvider.getIfAvailable();
        if (mongoRegistry != null) {
            for (OptzRule rule : mongoRegistry.rules()) {
                Mode configuredMode = modeResolver.modeOf(rule);
                Mode effectiveMode = runtimeControl.effectiveMode(rule, modeResolver);
                rules.add(ruleRow(rule.id(), rule.category().name(), rule.order(),
                        configuredMode, effectiveMode, inferSource(rule.id()), "mongodb"));
            }
            for (String extraMongoId : List.of(
                    MongoOperationTracker.RULE_ID,
                    MongoAsyncExplainAnalyzer.RULE_COLLSCAN,
                    MongoAsyncExplainAnalyzer.RULE_IN_MEMORY_SORT)) {
                Mode configuredMode = modeResolver.modeOfId(extraMongoId);
                Mode override = runtimeControl.overrideFor(extraMongoId);
                Mode effectiveMode = override != null ? override : configuredMode;
                rules.add(ruleRow(extraMongoId, "LINT", 950,
                        configuredMode, effectiveMode, inferSource(extraMongoId), "mongodb"));
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rawYaml", rawApplicationYaml);
        result.put("enabled", runtimeControl.isEnabled());
        result.put("dryRun", runtimeControl.isDryRun());
        result.put("defaultMode", properties.getDefaultMode().name());
        result.put("overrides", runtimeControl.modeOverrides());
        result.put("rules", rules);
        return result;
    }

    /** Live-updates unified RuntimeControl across both PostgreSQL and MongoDB engines. */
    @PostMapping("/config/control")
    public ResponseEntity<Map<String, Object>> updateControl(@RequestBody Map<String, Object> body) {
        if (body == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "Empty request body"));
        }
        if (body.get("enabled") instanceof Boolean b) {
            runtimeControl.setEnabled(b);
        }
        if (body.get("dryRun") instanceof Boolean b) {
            runtimeControl.setDryRun(b);
        }
        if (Boolean.TRUE.equals(body.get("resetOverrides"))) {
            runtimeControl.clearModeOverrides();
        }
        if (body.get("ruleId") instanceof String rawRuleId && !rawRuleId.isBlank()) {
            String ruleId = rawRuleId.trim().toUpperCase(Locale.ROOT);
            Object modeObj = body.get("mode");
            if (modeObj == null || "DEFAULT".equalsIgnoreCase(String.valueOf(modeObj))) {
                runtimeControl.overrideRuleMode(ruleId, null);
            } else {
                Mode mode = Mode.valueOf(String.valueOf(modeObj).trim().toUpperCase(Locale.ROOT));
                runtimeControl.overrideRuleMode(ruleId, mode);
            }
        }
        return ResponseEntity.ok(inspectConfig());
    }

    /** Evaluates arbitrary SQL against RuleEngine + SafeSqlRewriter without mutating the database. */
    @PostMapping("/playground")
    public Map<String, Object> playground(@RequestBody Map<String, String> body) {
        String sql = body == null ? "" : body.getOrDefault("sql", "");
        String activeTenant = body == null ? null : normalizeTenantParam(body.get("activeTenant"));
        RuleEngine previewEngine = new RuleEngine(
                sqlParser, ruleRegistry, modeResolver, Clock.systemUTC(), runtimeControl, schemaMetadata, null);
        Outcome outcome;
        if (activeTenant != null) {
            try (OptzTenantContext.Scope ignored = OptzTenantContext.open(activeTenant)) {
                outcome = previewEngine.evaluate(sql);
            }
        } else {
            outcome = previewEngine.evaluate(sql);
        }
        RewriteResult rewrite = rewriter.rewrite(sql, schemaMetadata, RewriteOptions.allSafe());

        List<Map<String, Object>> findings = outcome.findings().stream()
                .map(f -> Map.<String, Object>of(
                        "ruleId", f.ruleId(),
                        "severity", f.severity().name(),
                        "mode", f.mode().name(),
                        "message", f.message(),
                        "suggestion", f.suggestion() == null ? "" : f.suggestion()))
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

    /** Recent live findings and structured JSON audit logs. */
    @GetMapping("/events")
    public Map<String, Object> events() {
        return Map.of(
                "findings", eventStore.recentFindings(),
                "auditLogs", eventStore.recentAuditLogs());
    }

    /** Clears the in-memory telemetry buffer. */
    @DeleteMapping("/events")
    public Map<String, Object> clearEvents() {
        eventStore.clear();
        return Map.of("cleared", true);
    }

    /** Aggregated Micrometer telemetry across PostgreSQL and MongoDB for the workbench header. */
    @GetMapping("/metrics")
    public Map<String, Object> metrics() {
        double allowed = counterSum("dboptz.evaluations.total", "outcome", "allowed");
        double blocked = counterSum("dboptz.evaluations.total", "outcome", "blocked");
        double explainSubmitted = counterSum("dboptz.explain.total", "result", "submitted");
        double explainSeqScan = counterSum("dboptz.explain.total", "result", "seq_scan");
        double cacheHits = functionCounter("dboptz.parser.cache.hits");
        double cacheMisses = functionCounter("dboptz.parser.cache.misses");

        Map<String, Double> findingsByRule = new LinkedHashMap<>();
        for (Counter c : meterRegistry.find("dboptz.findings.total").counters()) {
            String rule = c.getId().getTag("rule");
            if (rule != null) {
                findingsByRule.merge(rule, c.count(), Double::sum);
            }
        }
        long mongoCollScans = findingsByRule.getOrDefault(MongoAsyncExplainAnalyzer.RULE_COLLSCAN, 0.0).longValue();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("allowed", (long) allowed);
        result.put("blocked", (long) blocked);
        result.put("explainSubmitted", (long) explainSubmitted);
        result.put("explainSeqScans", (long) explainSeqScan + mongoCollScans);
        result.put("mongoCollScans", mongoCollScans);
        result.put("parserCacheHits", (long) cacheHits);
        result.put("parserCacheMisses", (long) cacheMisses);
        result.put("findingsByRule", findingsByRule);
        return result;
    }

    private static Map<String, Object> ruleRow(
            String ruleId,
            String category,
            int order,
            Mode configuredMode,
            Mode effectiveMode,
            String source,
            String engine) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ruleId", ruleId);
        r.put("category", category);
        r.put("order", order);
        r.put("configuredMode", configuredMode.name());
        r.put("effectiveMode", effectiveMode.name());
        r.put("overridden", effectiveMode != configuredMode);
        r.put("source", source);
        r.put("engine", engine);
        return r;
    }

    private static String normalizeTenantParam(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "off".equalsIgnoreCase(trimmed) || "none".equalsIgnoreCase(trimmed)) {
            return null;
        }
        return trimmed;
    }

    private static String inferSource(String ruleId) {
        if (ruleId.startsWith("MONGO_")) {
            if (ruleId.contains("TENANT")) {
                return "MongoDB SaaS";
            }
            if (ruleId.contains("AI_SANDBOX")) {
                return "MongoDB AI Sandbox";
            }
            if (ruleId.contains("N_PLUS_ONE")) {
                return "MongoDB Lifecycle";
            }
            if (ruleId.contains("COLLSCAN") || ruleId.contains("IN_MEMORY_SORT")) {
                return "MongoDB Explain";
            }
            return "MongoDB Core";
        }
        if (ruleId.contains("LEDGER") || ruleId.contains("PII")) {
            return "Fintech Pack";
        }
        if (ruleId.contains("TENANT")) {
            return "SaaS Pack";
        }
        if (ruleId.contains("AI_SANDBOX") || ruleId.contains("COMPLEXITY")) {
            return "AI Sandbox Pack";
        }
        return "SQL Core";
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

    private static String loadRawYaml() {
        try (InputStream is = new ClassPathResource("application.yml").getInputStream()) {
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            return "# Unable to read application.yml: " + ex.getMessage();
        }
    }

    private double counterSum(String name, String tagKey, String tagVal) {
        double sum = 0.0;
        for (Counter c : meterRegistry.find(name).tag(tagKey, tagVal).counters()) {
            sum += c.count();
        }
        return sum;
    }

    private double functionCounter(String name) {
        FunctionCounter fc = meterRegistry.find(name).functionCounter();
        return fc == null ? 0.0 : fc.count();
    }
}
