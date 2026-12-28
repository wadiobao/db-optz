# Production Rollout Playbook & Spring Boot Ecosystem Guide

This guide covers a low-risk, staged production rollout for `sql-optz` and how it interacts with standard Spring Boot 3 data-access libraries.

---

## 1. Three-Week Zero-Risk Rollout Plan

### Week 1 — Observe Baseline (Zero Blocking)

Deploy `sql-optz` in pure observation mode to establish a baseline of findings, parser cache hit ratio, and any unsupported PostgreSQL syntax:

```yaml
sql-optz:
  enabled: true
  default-mode: OBSERVE
  dry-run: true
  audit:
    enabled: true
    min-severity: WARN
  parser:
    max-sql-length: 100000
    cache-max-weight: 8000000
```

**Exit criteria before Week 2:**
- `sqloptz_parser_cache_hits_total` hit ratio > 90% on steady-state traffic.
- `sqloptz_parser_failures_total` reviewed:
  - If `status="too_long"` appears on large Hibernate/jOOQ queries, raise `sql-optz.parser.max-sql-length` (e.g., `250000`).
  - If `status="failed"` appears on legitimate PostgreSQL extensions/DDL/maintenance queries, wrap those specific trusted call sites with `SqlOptzBypass.runUnchecked("TICKET-ID: reason", ...)` or `@SqlOptzBypass`.
- Verify Flyway/Liquibase startup migrations succeed cleanly (see Section 2).

### Week 2 — Dry-Run Enforcement & Incident Drill

Switch critical guard rules to `ENFORCE` while keeping `dry-run: true`, and enable `SUGGEST` for lint rules:

```yaml
sql-optz:
  enabled: true
  default-mode: SUGGEST
  dry-run: true
  rules:
    GUARD_MULTI_STATEMENT: ENFORCE
    GUARD_WRITE_WITHOUT_WHERE: ENFORCE
    GUARD_LEDGER_APPEND_ONLY: ENFORCE
  explain:
    enabled: true
    sample-rate: 0.05
    max-concurrency: 2
```

**Exit criteria before Week 3:**
- Zero unexpected `ENGINE_DRY_RUN` findings over 5–7 days of normal + batch/cron traffic.
- If `read-only: true` is enabled on replica services, confirm any custom read-only PostgreSQL functions are allow-listed via a custom `ParserConfig` bean (`ParserConfig.defaults().withPureFunctions(List.of("my_pure_fn"))`).
- Run a staging incident drill: verify `POST /actuator/sqloptz` (`{"dryRun": true}` and `{"enabled": false}`) responds immediately and fires the `SqlOptzKillSwitchActive` alert.

### Week 3 — Selective Enforcement in Production

Flip `dry-run: false` for critical guard rules while keeping performance lint rules in `SUGGEST`:

```yaml
sql-optz:
  enabled: true
  default-mode: SUGGEST
  dry-run: false
  rules:
    GUARD_MULTI_STATEMENT: ENFORCE
    GUARD_WRITE_WITHOUT_WHERE: ENFORCE
    GUARD_LEDGER_APPEND_ONLY: ENFORCE
```

### Production Incident Response SOP

If a deployment introduces a legitimate query that trips a guard rule in production:
1. **Mitigate in <10 seconds without restart**:
   - Prefer downgrading just the offending rule: `POST /actuator/sqloptz` with `{"ruleId": "<RULE_ID>", "mode": "OBSERVE"}`.
   - Or switch globally to dry-run: `{"dryRun": true}`.
   - Or trigger the zero-parse kill-switch: `{"enabled": false}`.
2. **Diagnose**: Correlate `statementId` from `SqlGuardViolationException` / `io.github.wadiobao.sqloptz.audit` with application stack traces.
3. **Permanent fix**: Fix the unsafe query, raise `sql-optz.parser.max-sql-length`, or scope a documented `@SqlOptzBypass(rules = ..., reason = "TICKET-123: ...")` on the trusted maintenance method, then re-enable enforcement.

---

## 2. Spring Boot 3 Ecosystem Compatibility

| Library / Framework | Status | Automatic Behavior & Configuration Notes |
|---|---|---|
| **HikariCP** | Supported & Tested | `SmartDataSourceProxy` wraps `HikariDataSource` transparently and forwards `unwrap(HikariDataSource.class)` / `isWrapperFor(...)` so metrics, pool health indicators, and shutdown hooks keep working. |
| **Flyway** | Auto-Handled | `SqlOptzAutoConfiguration` registers a `FlywayConfigurationCustomizer` that automatically unwraps `SmartDataSourceProxy` to the raw underlying `DataSource` for schema migrations (DDL, multi-statement SQL scripts). Beans annotated with `@FlywayDataSource` are also skipped automatically. |
| **Liquibase** | Auto-Handled | `SqlOptzDataSourceBeanPostProcessor` unwraps `SpringLiquibase`'s `DataSource` before initialization and skips beans annotated with `@LiquibaseDataSource`. |
| **Hibernate / Spring Data JPA** | Supported | Works transparently through the wrapped `DataSource`. All bound `?` parameters are inspected safely via `ParamHints` (e.g., `LIKE ?`, `OFFSET ?`) without storing literals. For very large entity graphs / multi-join queries, tune `sql-optz.parser.max-sql-length` (default `100000`) and `sql-optz.parser.cache-max-weight` (default `8000000`). |
| **JdbcTemplate / JdbcClient** | Supported | `SqlGuardViolationException` extends `SQLException` and is translated by Spring into `UncategorizedSQLException` (`DataAccessException`) with `getRootCause()` exposing `getSQLState()` (`SO001`–`SO003`), `getRuleId()`, and `getStatementId()`. |
| **jOOQ & MyBatis** | Supported | Both execute through standard JDBC `PreparedStatement` / `Statement` over the Spring `DataSource`. Use `SqlOptzBypass` or `@SqlOptzBypass` for intentional maintenance/batch jobs (e.g., truncating staging tables). |
| **Multiple DataSources** | Supported | Exclude specific DataSource bean names (e.g., batch/migration/analytics pools) via `sql-optz.datasource.exclude-bean-names: [migrationDataSource, batchDataSource]`. |

---

## 3. Programmatic Escape Hatch Guidelines

`sql-optz` intentionally **never** supports SQL comment hints (such as `/* sql-optz:ignore */`), because SQL comments can be injected via untrusted input.

Instead, use the audited Java or Spring AOP escape hatches:

### Option A: Java Scoped API (`SqlOptzBypass`)

```java
// Narrowest scope: suppress only one specific rule with a mandatory audit reason
SqlOptzBypass.suppressRules(
        Set.of("GUARD_WRITE_WITHOUT_WHERE"),
        "JIRA-1420: nightly staging table cleanup",
        () -> jdbcTemplate.update("DELETE FROM staging_import_buffer")
);

// Full bypass: for trusted PostgreSQL DDL/extension syntax JSqlParser cannot parse
SqlOptzBypass.runUnchecked(
        "JIRA-1421: refresh materialized view concurrently",
        () -> jdbcTemplate.execute("REFRESH MATERIALIZED VIEW CONCURRENTLY mv_daily_totals")
);
```

### Option B: Spring AOP Annotation (`@SqlOptzBypass`)

Requires `org.springframework.boot:spring-boot-starter-aop` on the classpath:

```java
@Service
public class StagingCleanupService {

    @SqlOptzBypass(
            rules = {"GUARD_WRITE_WITHOUT_WHERE"},
            reason = "JIRA-1420: nightly staging table cleanup"
    )
    public void purgeStagingBuffer() {
        jdbcTemplate.update("DELETE FROM staging_import_buffer");
    }
}
```

Every execution inside `SqlOptzBypass` or `@SqlOptzBypass`:
1. Is strictly thread-scoped and guaranteed to restore the previous state in a `finally` block (nested scopes are supported).
2. Emits an `ENGINE_BYPASS` finding containing the audit `reason` (sanitized & capped at 120 chars).
3. Increments `sqloptz.bypass.total{scope="rule"|"all"}` so security teams can monitor and alert on bypass usage.
