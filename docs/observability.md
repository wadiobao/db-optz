# Observability, Telemetry & Alerting

`db-optz` is designed to be observable out of the box while maintaining **zero SQL literal leakage** across logs, exceptions, audit trails, and metrics. Every statement is referenced only by a short SHA-256 fingerprint (`statementId`).

---

## 1. Micrometer Metrics Catalog

When `io.micrometer:micrometer-core` and a Spring `MeterRegistry` bean are on the classpath, `DbOptzSqlAutoConfiguration` automatically binds `MicrometerOptzMetrics` to the rule engine, finding publisher, async `EXPLAIN` analyzer, and `SqlParser` Caffeine cache.

| Metric Name (Micrometer) | Prometheus Name | Type | Tags | Description |
|---|---|---|---|---|
| `dboptz.evaluations.total` | `sqloptz_evaluations_total` | Counter | `outcome` (`allowed` \| `blocked`) | Total SQL statements evaluated by `RuleEngine` |
| `dboptz.findings.total` | `sqloptz_findings_total` | Counter | `rule`, `severity` (`INFO` \| `WARN` \| `ERROR`), `mode` (`OBSERVE` \| `SUGGEST` \| `ENFORCE`) | Total findings emitted by rules, engine notices (`ENGINE_DRY_RUN`, `ENGINE_BYPASS`), and `EXPLAIN_SEQ_SCAN` |
| `dboptz.parser.failures.total` | `sqloptz_parser_failures_total` | Counter | `status` (`failed` \| `timeout` \| `too_long`) | Statements that failed JSqlParser analysis, timed out, exceeded `max-sql-length`, or contained unsupported syntax |
| `dboptz.bypass.total` | `sqloptz_bypass_total` | Counter | `scope` (`all` \| `rule` \| `kill_switch`) | Evaluations bypassed via `OptzBypass` / `@DbOptzBypass` (`all`, `rule`) or global Actuator kill-switch (`kill_switch`) |
| `dboptz.explain.total` | `sqloptz_explain_total` | Counter | `result` (`submitted` \| `dropped_dedupe` \| `dropped_sample` \| `dropped_rate_limit` \| `dropped_busy` \| `skipped_parameterized` \| `seq_scan` \| `high_cost_sort` \| `nested_loop_high_rows` \| `inefficient_index_filter` \| `stale_stats` \| `disk_spill_risk` \| `covering_index_opportunity` \| `collscan` \| `in_memory_sort` \| `mongo_esr_violation` \| `mongo_uncovered_id` \| `ok` \| `error`) | Async planner-only PostgreSQL `EXPLAIN (FORMAT JSON)` and MongoDB `QUERY_PLANNER` lifecycle events |
| `dboptz.parser.cache.hits` | `sqloptz_parser_cache_hits_total` | FunctionCounter | — | Total `SqlParser` Caffeine AST-summary cache hits |
| `dboptz.parser.cache.misses` | `sqloptz_parser_cache_misses_total` | FunctionCounter | — | Total `SqlParser` Caffeine AST-summary cache misses |
| `dboptz.parser.cache.evictions` | `sqloptz_parser_cache_evictions_total` | FunctionCounter | — | Total `SqlParser` Caffeine cache evictions (increase `db-optz.parser.cache-max-weight` if climbing steadily) |

---

## 2. Real Log & Error Formats

### A. Findings Logger (`io.github.wadiobao.dboptz.findings`)

Single-line structured log format (control characters sanitized; throttled per `rule:stmt:mode` via `db-optz.log-throttle`):

```text
ERROR io.github.wadiobao.dboptz.findings -- rule=GUARD_WRITE_WITHOUT_WHERE severity=ERROR mode=ENFORCE stmt=f4f8f8c2668e message=UPDATE or DELETE without an effective WHERE clause would affect every row suggestion=Add a selective WHERE clause, or run the statement outside the guarded connection
WARN  io.github.wadiobao.dboptz.findings -- rule=ENGINE_DRY_RUN severity=WARN mode=OBSERVE stmt=f4f8f8c2668e message=dry run: the statement would have been blocked (GUARD_WRITE_WITHOUT_WHERE) suggestion=-
WARN  io.github.wadiobao.dboptz.findings -- rule=LINT_LEADING_WILDCARD severity=WARN mode=SUGGEST stmt=8b21c4e9a103 message=LIKE/ILIKE pattern starts with a wildcard and cannot use a standard B-tree index suggestion=Avoid leading % wildcards or use a PostgreSQL pg_trgm GIN/GiST index
WARN  io.github.wadiobao.dboptz.findings -- rule=ENGINE_BYPASS severity=WARN mode=OBSERVE stmt=3d1a90f7c820 message=bypassed (GUARD_WRITE_WITHOUT_WHERE): TICKET-42: nightly temp table purge suggestion=-
```

### B. Structured JSON Audit Logger (`io.github.wadiobao.dboptz.audit`)

Enabled via `db-optz.audit.enabled: true` (default `min-severity: ERROR`). Suitable for Splunk, Datadog, Loki, or banking SIEM ingestion with zero SQL literal leakage:

```json
{"event":"DB_GUARD_AUDIT","timestamp":"2026-12-28T02:15:00Z","ruleId":"GUARD_LEDGER_APPEND_ONLY","severity":"ERROR","mode":"ENFORCE","statementId":"a9f31c02b4e1","message":"append-only ledger table cannot be modified or deleted: ledger_entries"}
```

### C. JDBC Exception SQLStates (`SqlGuardViolationException`)

`SqlGuardViolationException` extends `java.sql.SQLException` so Spring's `DataAccessException` translation and transaction rollbacks behave normally:

| SQLState | `Reason` Enum | Meaning |
|---|---|---|
| `SO001` | `RULE_VIOLATION` | An enforcing `GUARD` rule detected a policy violation (e.g., `GUARD_WRITE_WITHOUT_WHERE`, `GUARD_MULTI_STATEMENT`, `GUARD_LEDGER_APPEND_ONLY`). |
| `SO002` | `UNPARSEABLE` | Statement could not be parsed (`FAILED`, `TIMEOUT`, `TOO_LONG`, or unsupported syntax) while at least one `GUARD` rule is in `ENFORCE` mode (fail-closed). |
| `SO003` | `ANALYSIS_ERROR` | A security rule or the engine encountered an unexpected internal exception while enforcing a `GUARD` rule (fail-closed). |

---

## 3. Runtime Control Endpoint (`/actuator/dboptz`)

When `spring-boot-starter-actuator` is on the classpath and `sqloptz` is exposed in `management.endpoints.web.exposure.include`, operators can inspect and change runtime enforcement state without restarting the JVM.

> **Security Note**: Protect `/actuator/dboptz` behind Spring Security (admin/SRE role) and internal-only management ports (`management.server.port`).

### Inspect Current State

```bash
curl -s http://localhost:8080/actuator/dboptz | jq
```

```json
{
  "enabled": true,
  "dryRun": false,
  "defaultMode": "SUGGEST",
  "configuredRules": {
    "GUARD_MULTI_STATEMENT": "ENFORCE",
    "GUARD_WRITE_WITHOUT_WHERE": "ENFORCE"
  },
  "runtimeModeOverrides": {}
}
```

### Emergency Actions (`POST /actuator/dboptz`)

```bash
# 1. Instant global kill-switch (zero-parse pass-through)
curl -X POST http://localhost:8080/actuator/dboptz \
  -H "Content-Type: application/json" \
  -d '{"enabled": false}'

# 2. Switch to dry-run mode (still logs ENGINE_DRY_RUN, stops blocking)
curl -X POST http://localhost:8080/actuator/dboptz \
  -H "Content-Type: application/json" \
  -d '{"enabled": true, "dryRun": true}'

# 3. Downgrade a single noisy rule to OBSERVE without disabling other guards
curl -X POST http://localhost:8080/actuator/dboptz \
  -H "Content-Type: application/json" \
  -d '{"ruleId": "GUARD_WRITE_WITHOUT_WHERE", "mode": "OBSERVE"}'

# 4. Clear all runtime per-rule overrides (revert to application.yml)
curl -X POST http://localhost:8080/actuator/dboptz \
  -H "Content-Type: application/json" \
  -d '{"clearOverrides": true}'
```

---

## 4. Prometheus Alerting Rules

```yaml
groups:
  - name: sql-optz
    rules:
      - alert: SqlOptzBlockedQueriesSpike
        expr: sum(rate(sqloptz_evaluations_total{outcome="blocked"}[5m])) by (application) > 1
        for: 2m
        labels:
          severity: critical
        annotations:
          summary: "sql-optz is actively blocking SQL statements in {{ $labels.application }}"
          description: "Rate of blocked SQL statements exceeded 1/s for 2m. Inspect io.github.wadiobao.dboptz.audit logs or toggle dryRun via /actuator/dboptz."

      - alert: SqlOptzParserFailureRateHigh
        expr: sum(rate(sqloptz_parser_failures_total[5m])) by (application, status) > 0.2
        for: 5m
        labels:
          severity: warning
        annotations:
          summary: "Elevated SQL parse failures ({{ $labels.status }}) in {{ $labels.application }}"
          description: "Check whether large ORM queries exceed db-optz.parser.max-sql-length or unsupported PostgreSQL syntax requires OptzBypass."

      - alert: SqlOptzKillSwitchActive
        expr: sum(rate(sqloptz_bypass_total{scope="kill_switch"}[5m])) by (application) > 0
        for: 5m
        labels:
          severity: warning
        annotations:
          summary: "sql-optz global kill-switch is disabled in {{ $labels.application }}"
          description: "SQL enforcement has been bypassed globally via /actuator/dboptz for over 5 minutes."

      - alert: SqlOptzParserCacheHitRateLow
        expr: |
          (
            rate(sqloptz_parser_cache_hits_total[10m])
            /
            clamp_min(rate(sqloptz_parser_cache_hits_total[10m]) + rate(sqloptz_parser_cache_misses_total[10m]), 1)
          ) < 0.85
        for: 15m
        labels:
          severity: warning
        annotations:
          summary: "sql-optz AST cache hit rate below 85% in {{ $labels.application }}"
          description: "Dynamic unparameterized SQL or insufficient db-optz.parser.cache-max-weight is causing frequent cache misses."
```

---

## 5. Key Grafana Dashboard Panels (PromQL)

- **Blocked vs. Allowed QPS**: `sum by (outcome) (rate(sqloptz_evaluations_total[1m]))`
- **Top Findings by Rule**: `topk(10, sum by (rule, severity) (increase(sqloptz_findings_total[15m])))`
- **Parser Cache Hit Ratio**: `sum(rate(sqloptz_parser_cache_hits_total[5m])) / clamp_min(sum(rate(sqloptz_parser_cache_hits_total[5m])) + sum(rate(sqloptz_parser_cache_misses_total[5m])), 1)`
- **Parser Failures by Status**: `sum by (status) (increase(sqloptz_parser_failures_total[15m]))`
- **Programmatic & Kill-Switch Bypasses**: `sum by (scope) (increase(sqloptz_bypass_total[15m]))`
- **Async EXPLAIN Outcomes**: `sum by (result) (rate(sqloptz_explain_total[5m]))`
