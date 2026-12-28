[![CI](https://github.com/wadiobao/sql-optz/actions/workflows/ci.yml/badge.svg)](https://github.com/wadiobao/sql-optz/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.wadiobao/sql-optz-spring-boot-starter?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.wadiobao/sql-optz-spring-boot-starter)
[![Java](https://img.shields.io/badge/Java-17%2B-ED8B00?logo=openjdk&logoColor=white)](https://adoptium.net/)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-15%20%7C%2016%20%7C%2017-4169E1?logo=postgresql&logoColor=white)](https://www.postgresql.org/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.x-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://www.apache.org/licenses/LICENSE-2.0)

**English** | [Tiếng Việt](README.vi.md)

# sql-optz

Fail-closed SQL security guard, PostgreSQL performance linter, provably-safe SQL rewriter, and async `EXPLAIN (FORMAT JSON)` analyzer for Java 17+ and Spring Boot 3.

## Modules

| Module | Purpose |
|---|---|
| `core` | Microkernel: pure-JDK public API & SPIs (`SqlStatementParser`, `SqlParserBackend`, `SqlOptzCache`, `RulePack`, `SchemaMetadata`, `SemanticTagParser`), fail-closed `RuleEngine`, universal guard/lint rules, `SafeSqlRewriter`, and `AuditLogListener` (only 3 runtime deps: `jsqlparser`, `caffeine`, `slf4j-api`) |
| `micrometer` | Standalone Micrometer metrics adapter (`MicrometerSqlOptzMetrics`) decoupled from `core` so alternative telemetry backends (e.g. OpenTelemetry) can implement the same pure-JDK interfaces |
| `jdbc-proxy` | `SmartDataSourceProxy` (`Connection` / `Statement` / `PreparedStatement` / `CallableStatement` / batch), non-blocking PostgreSQL `JdbcMetadataExtractor` (with `pg_description` semantic tags & startup warm-up), and `AsyncExplainAnalyzer` |
| `packs/fintech` | Pluggable Fintech pack (`sql-optz-pack-fintech`): `GUARD_LEDGER_APPEND_ONLY` (`@sqloptz:append-only`) and `PII` column access protection (`@sqloptz:pii`) |
| `packs/saas` | Pluggable Multi-Tenant SaaS pack (`sql-optz-pack-saas`): per-scope `GUARD_TENANT_ISOLATION` (CTEs/subqueries/joins, `@sqloptz:tenant-scoped`) and `GUARD_TENANT_INSERT_REQUIRED` |
| `packs/ai-sandbox` | Pluggable AI / Text-to-SQL Sandbox pack (`sql-optz-pack-ai-sandbox`): strict read-only + row-cap `GUARD_AI_SANDBOX` and `GUARD_COMPLEXITY_BUDGET` |
| `spring-boot-starter` | Zero-code Spring Boot 3 auto-configuration via `SqlOptzDataSourceBeanPostProcessor`, auto-discovery of `RulePack` modules under `sql-optz.packs.*`, `/actuator/sqloptz`, AOP `@SqlOptzBypass`, and Flyway/Liquibase unwrapping |
| `junit` | Shift-left JUnit 5 extension (`@AssertSqlOptzClean`) failing CI builds on disallowed `GUARD_*`, `LINT_*`, `LINT_N_PLUS_ONE`, and `EXPLAIN_*` findings |
| `testkit` | Shared Testcontainers PostgreSQL fixture (`PostgresFixture`) for integration & differential tests *(not published)* |
| `benchmarks` | JMH microbenchmarks (`-Pbenchmark`) measuring per-statement overhead *(not published)* |
| `demo` | Standalone Spring Boot 3 + Docker Compose fintech demo application |

## Installation

Available on **Maven Central** (no extra `<repositories>` required):

**Maven:**
```xml
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>sql-optz-spring-boot-starter</artifactId>
  <version>0.1.1</version>
</dependency>
```

**Gradle (Kotlin DSL):**
```kotlin
implementation("io.github.wadiobao:sql-optz-spring-boot-starter:0.1.1")
```

**Gradle (Groovy DSL):**
```groovy
implementation 'io.github.wadiobao:sql-optz-spring-boot-starter:0.1.1'
```

For plain Java / JDBC without Spring Boot, depend on `sql-optz-core` or `sql-optz-jdbc-proxy` directly.

## Quick Start (Spring Boot)

```yaml
sql-optz:
  enabled: true
  default-mode: SUGGEST       # OFF | OBSERVE | SUGGEST | ENFORCE
  dry-run: false
  read-only: false
  strict-semicolon: true
  rules:
    GUARD_MULTI_STATEMENT: ENFORCE
    GUARD_WRITE_WITHOUT_WHERE: ENFORCE
    GUARD_LEDGER_APPEND_ONLY: ENFORCE
  lint:
    large-offset: 1000
  metadata:
    enabled: true
    cache-ttl: 5m
    warmup-tagged-tables: true # Pre-load @sqloptz:* tagged tables from pg_description on startup
  explain:
    enabled: true              # Planner-only EXPLAIN (FORMAT JSON) — never ANALYZE
    max-concurrency: 2
    sample-rate: 0.1
    max-per-minute: 30
    dedupe-ttl: 10m
    min-rows-threshold: 1000
    statement-timeout: 500ms
  packs:                       # Auto-discovered RulePack modules (add sql-optz-pack-* dependency)
    fintech:
      ledger-tables: [ledger_entries]
      pii-enabled: true
      pii-blocking: false
    saas:
      enabled: true
      tenant-column: tenant_id
      tenant-tables: [orders, invoices]
      exempt-tables: [plans, currencies]
    ai-sandbox:
      enabled: false
      max-rows: 500
      max-joins: 4
      forbid-cartesian-join: true
      forbid-recursive-cte: true
  audit:
    enabled: true
    min-severity: ERROR
  parser:
    max-sql-length: 100000     # Increase for very large ORM/Hibernate queries
    parse-timeout: 2s
    cache-max-weight: 8000000  # ~8M chars of SQL templates
    cache-expire-after-access: 1h
  datasource:
    unwrap-migrations: true    # Auto-unwrap proxy for Flyway & Liquibase
    exclude-bean-names: []     # Optional DataSource bean names to skip
```

Every Spring-managed `DataSource` bean is automatically wrapped with `SmartDataSourceProxy`. Custom `SqlRule` and `SqlGuardListener` beans are picked up automatically, and Micrometer counters bind automatically whenever a `MeterRegistry` bean is present.

## Real-World Usage Examples

### 1. Handling Blocked Queries Globally in Spring Boot (`@RestControllerAdvice`)

When an enforcing `GUARD` rule blocks a query, `sql-optz` throws `SqlGuardViolationException` (a subclass of `SQLException`, wrapped by Spring's `DataAccessException` when using `JdbcTemplate` / JPA) **before the statement reaches PostgreSQL**:

```java
@RestControllerAdvice
public class SqlGuardExceptionHandler {

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<Map<String, Object>> handleSqlGuard(DataAccessException ex) {
        Throwable cause = ex.getRootCause();
        if (cause instanceof SqlGuardViolationException violation) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "code", violation.getSQLState(),         // SO001 | SO002 | SO003
                    "rule", violation.getRuleId(),           // e.g. GUARD_LEDGER_APPEND_ONLY
                    "statementId", violation.getStatementId(), // safe SHA-256 prefix, never SQL text
                    "message", violation.getMessage()
            ));
        }
        throw ex;
    }
}
```

Example structured JSON audit record written to logger `io.github.wadiobao.sqloptz.audit` (zero SQL literals leaked):

```json
{"event":"SQL_GUARD_AUDIT","timestamp":"2026-12-28T02:15:00Z","ruleId":"GUARD_LEDGER_APPEND_ONLY","severity":"ERROR","mode":"ENFORCE","statementId":"a9f31c02b4e1","message":"append-only ledger table cannot be modified or deleted: ledger_entries"}
```

### 2. Adding a Custom Rule or Table/Column Allow-List Bean (Spring Boot)

Register any `SqlRule` or `SqlGuardListener` as a Spring `@Bean`—auto-configuration merges it automatically into `RuleRegistry` / `FindingPublisher`:

```java
@Configuration
public class SqlPolicyConfig {

    /** Restrict an analytics service to specific tables and non-sensitive columns. */
    @Bean
    SqlRule reportingAllowlist() {
        return TableColumnAllowlistRule.builder()
                .allowTable("customers", "id", "full_name", "created_at")
                .allowTable("orders")
                .build();
    }

    /** Forward WARN/ERROR findings to an internal alerting channel (SIEM / Slack). */
    @Bean
    SqlGuardListener alertingListener() {
        return finding -> {
            if (finding.severity().isAtLeast(Severity.WARN)) {
                // Safe to forward: finding.message() and finding.fingerprint() never contain literals
                alertClient.send(finding.ruleId(), finding.fingerprint(), finding.message());
            }
        };
    }
}
```

### 3. Plain Java / JDBC Integration (Without Spring Boot)

Wrap any `DataSource` (e.g., HikariCP or `PGSimpleDataSource`) directly with `SmartDataSourceProxy`:

```java
DataSource rawDs = createHikariDataSource();

SqlStatementParser parser = CachingSqlParser.create(ParserConfig.defaults());
JdbcMetadataExtractor metadata = JdbcMetadataExtractor.nonBlocking(rawDs, Duration.ofMinutes(5), 1_000L);
metadata.warmUpTaggedTables(); // pre-load @sqloptz:* schema tags before serving traffic

List<SqlRule> rules = new ArrayList<>(RulePresets.allRecommended());
rules.add(LedgerAppendOnlyRule.of("ledger_entries"));
rules.add(PiiColumnAccessRule.advisory());

RuleEngine engine = new RuleEngine(
        parser,
        new RuleRegistry(rules),
        new ModeResolver(Mode.SUGGEST, Map.of(
                "GUARD_MULTI_STATEMENT", Mode.ENFORCE,
                "GUARD_WRITE_WITHOUT_WHERE", Mode.ENFORCE,
                "GUARD_LEDGER_APPEND_ONLY", Mode.ENFORCE
        )),
        Clock.systemUTC(),
        false,
        metadata
);

FindingPublisher publisher = new FindingPublisher(
        Severity.INFO,
        Duration.ofMinutes(1),
        List.of(new AuditLogListener(Severity.ERROR))
);

AsyncExplainAnalyzer explain = new AsyncExplainAnalyzer(
        rawDs, parser, publisher,
        new ExplainConfig(true, 2, 0.10, 30, Duration.ofMinutes(10), 1_000L, Duration.ofMillis(500)),
        ExplainMetrics.NOOP
);

DataSource guardedDs = new SmartDataSourceProxy(rawDs, engine, publisher, explain);

// Parameterised queries are checked safely via ParamHints (no literals stored)
try (Connection conn = guardedDs.getConnection();
     PreparedStatement ps = conn.prepareStatement(
             "SELECT id FROM customers WHERE email LIKE ? ORDER BY id LIMIT ? OFFSET ?")) {
    ps.setString(1, "%@example.com"); // triggers LINT_LEADING_WILDCARD
    ps.setInt(2, 20);
    ps.setLong(3, 5_000L);            // triggers LINT_LARGE_OFFSET
    ps.executeQuery();
}
```

### 4. Opt-In Safe SQL Rewriting (`SafeSqlRewriter`)

```java
SafeSqlRewriter rewriter = new SafeSqlRewriter();

// 1) Expands SELECT * in exact PostgreSQL column order (attnum)
RewriteResult r1 = rewriter.rewrite(
        "SELECT u.*, o.order_id FROM users u JOIN orders o ON o.user_id = u.id",
        metadata,
        RewriteOptions.allSafe());
// r1.rewritten() == true
// r1.sql() -> "SELECT u.id, u.email, u.nickname, o.order_id FROM users u JOIN orders o ON o.user_id = u.id"

// 2) Rewrites NOT IN -> NOT EXISTS only when BOTH columns are NOT NULL
RewriteResult r2 = rewriter.rewrite(
        "SELECT id FROM users WHERE id NOT IN (SELECT user_id FROM orders)",
        metadata,
        RewriteOptions.allSafe());
// r2.rewritten() == true -> "SELECT id FROM users WHERE NOT EXISTS (SELECT 1 FROM orders WHERE orders.user_id = users.id)"

// 3) Refuses fail-safe when subquery column is nullable (preserves 3-valued NULL semantics)
RewriteResult r3 = rewriter.rewrite(
        "SELECT id FROM users WHERE id NOT IN (SELECT promo_user_id FROM orders)",
        metadata,
        RewriteOptions.allSafe());
// r3.rewritten() == false, r3.sql() equals the original SQL verbatim
```

### 5. Programmatic Escape Hatch & Live Runtime Kill-Switch *(0.2.0)*

`sql-optz` intentionally **never** supports SQL comment hints (`/* sql-optz:ignore */`) so untrusted input can never inject a bypass directive. Instead, use audited Java/Spring scopes or Actuator:

```java
// Narrowest scope: suppress one specific rule with a mandatory audit reason
SqlOptzBypass.suppressRules(
        Set.of("GUARD_WRITE_WITHOUT_WHERE"),
        "JIRA-1420: nightly staging buffer cleanup",
        () -> jdbcTemplate.update("DELETE FROM staging_import_buffer")
);

// Spring AOP annotation (requires spring-boot-starter-aop on classpath)
@SqlOptzBypass(rules = {"GUARD_WRITE_WITHOUT_WHERE"}, reason = "JIRA-1420: staging cleanup")
public void purgeStagingBuffer() {
    jdbcTemplate.update("DELETE FROM staging_import_buffer");
}
```

Every bypass emits an `ENGINE_BYPASS` finding and increments `sqloptz.bypass.total{scope="rule"|"all"}`.

**Emergency Kill-Switch via Spring Boot Actuator (`/actuator/sqloptz`)** — mitigate incidents in seconds without restarting the JVM:

```bash
# Inspect live state
curl -s http://localhost:8080/actuator/sqloptz

# Instant global kill-switch (zero-parse pass-through)
curl -X POST http://localhost:8080/actuator/sqloptz -H "Content-Type: application/json" -d '{"enabled": false}'

# Downgrade a single rule to OBSERVE without disabling other guards
curl -X POST http://localhost:8080/actuator/sqloptz -H "Content-Type: application/json" -d '{"ruleId": "GUARD_WRITE_WITHOUT_WHERE", "mode": "OBSERVE"}'
```

### 6. Safe Production Rollout & Spring Boot 3 Ecosystem Compatibility

| Library / Framework | Status | Behavior |
|---|---|---|
| **HikariCP** | Verified | Transparently wrapped; `unwrap(HikariDataSource.class)` & pool lifecycle hooks preserved |
| **Flyway** | Auto-Handled | Auto-unwraps `SmartDataSourceProxy` via `FlywayConfigurationCustomizer` + skips `@FlywayDataSource` |
| **Liquibase** | Auto-Handled | Auto-unwraps `SpringLiquibase` before initialization + skips `@LiquibaseDataSource` |
| **Hibernate / Spring Data JPA** | Supported | Intercepts JDBC transparently; tune `sql-optz.parser.max-sql-length` for very large ORM queries |
| **JdbcTemplate / jOOQ / MyBatis** | Supported | Checks bound `?` values via `ParamHints`; use `SqlOptzBypass` for maintenance/batch jobs |

See the full 3-week rollout guide in [docs/rollout-playbook.md](docs/rollout-playbook.md).

### 7. Pluggable Domain Rule Packs, PostgreSQL Semantic Tagging & SPI Extensibility *(0.4.0)*

#### Drop-in Domain Rule Packs (`sql-optz-pack-*`)
Add only the domain pack your service needs — each pack depends solely on `sql-optz-core` and auto-registers via `java.util.ServiceLoader` under `sql-optz.packs.<id>.*`:

```xml
<!-- Multi-Tenant SaaS isolation (GUARD_TENANT_ISOLATION, GUARD_TENANT_INSERT_REQUIRED) -->
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>sql-optz-pack-saas</artifactId>
  <version>${sql-optz.version}</version>
</dependency>

<!-- AI / Text-to-SQL Sandbox (GUARD_AI_SANDBOX, GUARD_COMPLEXITY_BUDGET) -->
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>sql-optz-pack-ai-sandbox</artifactId>
  <version>${sql-optz.version}</version>
</dependency>

<!-- Fintech & Banking (GUARD_LEDGER_APPEND_ONLY, GUARD/LINT_PII_COLUMN_ACCESS) -->
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>sql-optz-pack-fintech</artifactId>
  <version>${sql-optz.version}</version>
</dependency>
```

#### PostgreSQL Semantic Tagging (`COMMENT ON TABLE / COLUMN`)
Instead of repeating sensitive table names across every microservice's YAML, DBAs can annotate PostgreSQL once via standard `COMMENT ON` (read from `pg_description` with **zero extra catalog round-trips**):

```sql
COMMENT ON TABLE ledger_entries IS 'Immutable financial ledger @sqloptz:append-only';
COMMENT ON TABLE invoices       IS 'Customer billing @sqloptz:tenant-scoped(tenant_id)';
COMMENT ON TABLE plans          IS 'Shared catalog @sqloptz:global';
COMMENT ON COLUMN users.ssn     IS 'Tax ID @sqloptz:pii';
```

Set `sql-optz.metadata.warmup-tagged-tables: true` to pre-load all `@sqloptz:*`-tagged tables on startup so tag-driven security guards never face a cold-start fail-open window.

#### Architectural Independence SPIs
`sql-optz-core` seals all third-party libraries behind pure-JDK SPIs (enforced by CI `PublicApiBoundaryTest`):
- **Swap SQL parser backend:** register a `@Bean SqlParserBackend` (or `META-INF/services/...SqlParserBackend`) to plug in `libpg_query` (JNI/FFM) without touching `RuleEngine`, rules, or `jdbc-proxy`.
- **Swap cache backend:** register a `@Bean SqlOptzCacheFactory` to replace the default Caffeine adapter (`CaffeineSqlOptzCache`).
- **Swap telemetry backend:** `sql-optz-core` has zero Micrometer dependency; implement `EvaluationMetrics` / `ExplainMetrics` / `SqlGuardListener` directly for OpenTelemetry or use `sql-optz-micrometer`.

## Performance & Memory Footprint (JMH Benchmarks)

Measured with **JMH 1.37** on **JDK 17.0.12 (HotSpot 64-Bit)** against a realistic 2-table PostgreSQL `JOIN` query (`AverageTime` + `SampleTime`, 1 thread, warm Caffeine AST-summary cache):

| Benchmark | Avg | p50 | p95 | p99 | What It Measures |
|---|---|---|---|---|---|
| `rawPreparedStatementBaseline` | `0.004 µs` | `<0.10 µs` | `0.10 µs` | `0.10 µs` | Raw JDBC stub baseline (no proxy) |
| `parseCacheHit` | `0.064 µs` | `0.10 µs` | `0.20 µs` | `1.10 µs` | Warm Caffeine `SqlStatementInfo` cache lookup |
| `runtimeKillSwitchDisabled` | `0.213 µs` | `0.20 µs` | `0.40 µs` | `0.50 µs` | Proxy pass-through when `/actuator/sqloptz` kill-switch is off |
| `evaluateFullRulePackCached` | `1.35 µs` | `1.20 µs` | `3.20 µs` | `3.40 µs` | Full recommended + fintech rule pack on cached AST |
| `proxyPreparedStatementExecute` | `1.73 µs` | `1.50 µs` | `3.60 µs` | `3.80 µs` | End-to-end `SmartDataSourceProxy` + `ParamHints` + full rules (**+1.72 µs** vs raw JDBC) |
| `parseCacheMiss` | `392.5 µs` | `354.3 µs` | `547.8 µs` | `1,028.6 µs` | One-time cold JSqlParser parse per distinct SQL template |

**Caffeine Cache Heap Footprint** (`CacheMemoryEstimator` — JSqlParser AST nodes are discarded immediately, only lightweight immutable summaries are cached):
- **1,000 distinct SQL templates**: `1.32 MB` (~`1.39 KB`/entry, 0 evictions)
- **10,000 distinct SQL templates**: `12.36 MB` (~`1.30 KB`/entry, 0 evictions)

> On steady-state traffic (warm cache), `sql-optz` adds **~1.7 µs average (`p99 = 3.8 µs`)** per statement — negligible compared to a typical 1–5 ms PostgreSQL network round-trip.

## Observability, Logs & Metrics

Real single-line finding logs (`io.github.wadiobao.sqloptz.findings`, throttled per `rule:stmt:mode`, zero SQL literals):

```text
ERROR io.github.wadiobao.sqloptz.findings -- rule=GUARD_WRITE_WITHOUT_WHERE severity=ERROR mode=ENFORCE stmt=f4f8f8c2668e message=UPDATE or DELETE without an effective WHERE clause would affect every row suggestion=Add a selective WHERE clause, or run the statement outside the guarded connection
WARN  io.github.wadiobao.sqloptz.findings -- rule=LINT_LEADING_WILDCARD severity=WARN mode=SUGGEST stmt=8b21c4e9a103 message=LIKE/ILIKE pattern starts with a wildcard and cannot use a standard B-tree index suggestion=Avoid leading % wildcards or use a PostgreSQL pg_trgm GIN/GiST index
```

Auto-registered Micrometer metrics when a `MeterRegistry` is present:
- `sqloptz.evaluations.total{outcome="allowed|blocked"}`
- `sqloptz.findings.total{rule,severity,mode}`
- `sqloptz.parser.failures.total{status="failed|timeout|too_long"}`
- `sqloptz.bypass.total{scope="all|rule|kill_switch"}`
- `sqloptz.explain.total{result="executed|skipped_*|error"}`
- `sqloptz.parser.cache.{hits,misses,evictions}`

See [docs/observability.md](docs/observability.md) for SQLState codes (`SO001`–`SO003`), Prometheus `AlertRule` YAML, and Grafana PromQL queries.

## Built-in Rules

| Rule ID | Category | Severity | Summary |
|---|---|---|---|
| `GUARD_MULTI_STATEMENT` | `GUARD` | `ERROR` | Blocks multi-statement SQL (optional strict interior-semicolon mode) |
| `GUARD_READ_ONLY` | `GUARD` | `ERROR` | Blocks DML, DDL, session/tx control, opaque statements, and non-allowlisted functions |
| `GUARD_TABLE_COLUMN_ALLOWLIST` | `GUARD` | `ERROR` | Restricts access to allow-listed tables and per-table columns |
| `GUARD_WRITE_WITHOUT_WHERE` | `GUARD` | `ERROR` | Blocks `UPDATE`/`DELETE` without `WHERE` or with tautologies (`1 = 1`, `true`), including in CTEs |
| `GUARD_LEDGER_APPEND_ONLY` *(pack-fintech)* | `GUARD` | `ERROR` | Enforces append-only immutability on configured or `@sqloptz:append-only` ledger tables (blocks `UPDATE`/`DELETE`/`ON CONFLICT DO UPDATE`/CTEs) |
| `GUARD_TENANT_ISOLATION` *(pack-saas, 0.4.0)* | `GUARD` | `ERROR` | Enforces conjunctive `AND tenant_id = ?` isolation in every `SELECT`/`UPDATE`/`DELETE` scope (including CTEs/subqueries/joins; rejects `OR` & self-comparison bypasses) |
| `GUARD_TENANT_INSERT_REQUIRED` *(pack-saas, 0.4.0)* | `GUARD` | `ERROR` | Requires explicit `INSERT` target column list containing the tenant column on tenant-scoped tables |
| `GUARD_AI_SANDBOX` *(pack-ai-sandbox, 0.4.0)* | `GUARD` | `ERROR` | Strict read-only sandbox for LLM/BI SQL: blocks writes, non-pure functions (`pg_sleep`, `pg_read_file`), system catalogs (`pg_catalog`), row locks, and missing/`LIMIT > maxRows` |
| `GUARD_COMPLEXITY_BUDGET` *(pack-ai-sandbox, 0.4.0)* | `GUARD` | `ERROR` | Caps `JOIN` count, subquery depth, and CTE count; blocks Cartesian joins (`CROSS JOIN` / comma-joins) and `WITH RECURSIVE` DoS |
| `LINT_SELECT_STAR` | `LINT` | `INFO` | Flags `SELECT *` and `SELECT table.*` (ignores `COUNT(*)`) |
| `LINT_LEADING_WILDCARD` | `LINT` | `WARN` | Flags `LIKE`/`ILIKE` patterns starting with `%` (literal and `PreparedStatement` `?`) |
| `LINT_LARGE_OFFSET` | `LINT` | `WARN` | Flags `OFFSET` above threshold (default `1000`, literal and `PreparedStatement` `?`) |
| `LINT_FUNCTION_ON_INDEXED_COLUMN` | `LINT` | `WARN` | Flags functions wrapping B-tree leading indexed columns (respects PostgreSQL expression indexes) |
| `LINT_IMPLICIT_TYPE_CAST` *(0.3.0)* | `LINT` | `WARN` | Cross-references PostgreSQL column types with bound `PreparedStatement` `ParamType` to catch index-breaking implicit casts |
| `LINT_INDEX_LEFTMOST_PREFIX` *(0.3.0)* | `LINT` | `WARN` | Flags predicates filtering non-leading columns of composite B-tree indexes when the leading column is omitted |
| `LINT_UNBOUNDED_SELECT` *(0.3.0)* | `LINT` | `WARN` | Flags `SELECT` without `LIMIT`/aggregates on large tables (`reltuples >= 100k`), exempting PK/unique point lookups |
| `LINT_UNINDEXED_FOREIGN_KEY` *(0.3.0)* | `LINT` | `WARN` | Flags parent `DELETE`/`UPDATE` and child `JOIN`s on unindexed PostgreSQL foreign keys with `CREATE INDEX CONCURRENTLY` hint |
| `LINT_LARGE_IN_LIST` *(0.3.0)* | `LINT` | `WARN` | Flags `IN (?, ...)` lists > 100 items, recommending PostgreSQL array binding (`= ANY(?)`) |
| `LINT_N_PLUS_ONE` *(0.3.0)* | JDBC Lifecycle | `WARN` | Detects repeated identical `SELECT` loops per transaction/connection session (ignores `addBatch()`) |
| `GUARD_LONG_TRANSACTION` *(0.3.0)* | JDBC Lifecycle | `WARN` | Detects long-running or `idle in transaction` sessions (> 5s or > 100 statements; opt-in `ENFORCE`) |
| `LINT_PII_COLUMN_ACCESS` | `LINT` / `GUARD` | `WARN` / `ERROR` | Detects PII column access (and `SELECT *` on tables with PII columns via `SchemaMetadata`) |
| `EXPLAIN_*` (`SEQ_SCAN`, `HIGH_COST_SORT`, `NESTED_LOOP_HIGH_ROWS`, `INEFFICIENT_INDEX_FILTER`, `STALE_STATS`) | Async Explain | `WARN` | Planner-only `EXPLAIN (FORMAT JSON)` + `pg_stat_user_tables` intelligence (never `ANALYZE`) |

See [docs/rules.md](docs/rules.md) and [docs/limitations.md](docs/limitations.md) for details and security boundaries.

## Safe SQL Rewriter

`SafeSqlRewriter` provides opt-in, fail-safe transformations backed by `SchemaMetadata` and verified by PostgreSQL differential tests (`DifferentialRewriteIT`):
- **`SELECT *` expansion**: Expands `*` and `alias.*` preserving exact PostgreSQL `attnum` column order when all base tables are known and no `NATURAL`/`USING` join is present.
- **`NOT IN` -> `NOT EXISTS`**: Rewrites only when **both** outer and subquery columns are proven `NOT NULL` in `SchemaMetadata`; refuses otherwise to preserve SQL three-valued `NULL` semantics.
- **`OR` chain -> `IN (...)`** *(0.3.0)*: Collapses `col = v1 OR col = v2 ...` on the exact same column against non-null constants or `?` placeholders into `col IN (v1, v2, ...)`.
- **Redundant subquery `ORDER BY`** *(0.3.0)*: Removes `ORDER BY` inside subqueries lacking `LIMIT`/`OFFSET`/`FETCH` and `DISTINCT`/`DISTINCT ON` (preserving PostgreSQL order-sensitive aggregates like `string_agg`/`array_agg`).

### Shift-Left CI Assertions (`sql-optz-junit`, *0.3.0*)

Fail Pull Requests automatically when an integration test emits `LINT_N_PLUS_ONE`, `LINT_IMPLICIT_TYPE_CAST`, or any `WARN`/`ERROR` finding:

```java
@SpringBootTest(properties = "sql-optz.testing.record-findings=true")
class OrderServiceIT {

    @Test
    @AssertSqlOptzClean(failOnRules = {"LINT_SELECT_STAR"})
    void listOrdersShouldHaveNoNPlusOneOrImplicitCasts() {
        orderService.listRecentOrders(42L);
    }
}
```

## Comparison with `datasource-proxy` and `p6spy`

| Capability | `sql-optz` | `datasource-proxy` | `p6spy` |
|---|---|---|---|
| **Primary goal** | Fail-closed SQL security guard + PostgreSQL lint/explain | JDBC execution listener & tracing | Transparent SQL logging & timing |
| **Fail-closed blocking before DB** | Built-in (`SqlGuardViolationException`, `SO001`–`SO003`) | Manual via custom listener | No |
| **PostgreSQL AST & effect analysis** | Built-in (JSqlParser + Caffeine summary cache) | None | None |
| **Schema & expression-index aware lint** | Built-in (`JdbcMetadataExtractor` + `pg_catalog`) | None | None |
| **Fintech rules & JSON audit log** | Built-in (`LedgerAppendOnlyRule`, `PiiColumnAccessRule`, `AuditLogListener`) | None | None |
| **Literal-safe logging & `ParamHints`** | Never logs SQL literals; inspects `?` safely | Logs parameters if configured | Logs parameters |
| **Spring Boot auto-configuration** | Built-in `BeanPostProcessor` starter | Third-party starter | Third-party starter / URL driver |

## Build, Test, Mutation & JMH Benchmarks

Requires Java 17+:

```bash
# Unit & property-based tests (no Docker required)
./mvnw -B test

# Full verification including PostgreSQL Testcontainers & differential tests
./mvnw -B verify

# Mutation testing (PIT) on core rules, engine, and rewriter
./mvnw -B -Pmutation -pl core test-compile org.pitest:pitest-maven:mutationCoverage

# JMH microbenchmarks (avgt + sample p50/p95/p99) & Caffeine heap probe
./mvnw -B -Pbenchmark -pl benchmarks -am -DskipTests package
java -jar benchmarks/target/benchmarks.jar
java -cp benchmarks/target/benchmarks.jar io.github.wadiobao.sqloptz.bench.CacheMemoryEstimator
```

## Full-Stack Demo (PostgreSQL + Spring Boot + Next.js in One Compose)

Run the entire demo stack (PostgreSQL 16, Spring Boot 3 backend using `sql-optz-spring-boot-starter:0.1.1` from Maven Central, and Next.js interactive dashboard) with a single command:

```bash
cd demo
docker compose up --build
```

- **Frontend Console**: http://localhost:3000 (live KPIs, one-click guard/lint/EXPLAIN scenarios, SQL Playground + `SafeSqlRewriter` preview, real-time Findings & JSON Audit stream)
- **Backend API**: http://localhost:8080 (`GET /demo/customers`, `GET /demo/pii`, `GET /demo/non-sargable`, `GET /demo/slow-search`, `GET /demo/seq-scan`, `POST /demo/ledger/append`, `POST /demo/ledger/tamper`, `POST /demo/playground`, `GET /actuator/metrics/sqloptz.evaluations.total`)
- **PostgreSQL 16**: `localhost:5432` (`fintech_demo`)

## Roadmap Progress

- [x] **Phase 1**: Multi-module Maven setup, JSqlParser + Caffeine cache, fail-closed `RuleEngine`, Testcontainers + GitHub Actions CI
- [x] **Phase 2**: Read-only guard, multi-statement guard, `UPDATE`/`DELETE` without `WHERE`, table/column allow-list, basic lint rules, bypass test suite & security docs
- [x] **Phase 3**: `SchemaMetadata` + PostgreSQL `JdbcMetadataExtractor`, `LINT_FUNCTION_ON_INDEXED_COLUMN`, `ParamHints`, `SmartDataSourceProxy`, Spring Boot starter & comparison table
- [x] **Phase 4**: Async `EXPLAIN (FORMAT JSON)` analyzer (`Semaphore`, dedupe, sampling, rate-limit, PG 16+ `GENERIC_PLAN`) & Micrometer metrics
- [x] **Phase 5**: `SafeSqlRewriter`, PostgreSQL differential tests, property-based & PIT mutation testing, JMH benchmarks, Fintech rule pack & JSON audit log, bilingual README, Spring Boot demo & Maven Central release
- [x] **v0.2.0 Production Readiness**: Programmatic `SqlOptzBypass` & `@SqlOptzBypass` AOP, lock-free `RuntimeControl` & `/actuator/sqloptz` kill-switch, Flyway/Liquibase auto-unwrap & HikariCP compatibility, JMH p50/p95/p99 benchmarks, observability & rollout playbooks
- [x] **v0.3.0 PostgreSQL Deep Intelligence & Shift-Left CI**: `LINT_IMPLICIT_TYPE_CAST`, `LINT_N_PLUS_ONE`, `GUARD_LONG_TRANSACTION`, `LINT_INDEX_LEFTMOST_PREFIX`, `LINT_UNBOUNDED_SELECT`, `LINT_UNINDEXED_FOREIGN_KEY`, `LINT_LARGE_IN_LIST`, 5-signal `AsyncExplainAnalyzer`, `SafeSqlRewriter` (`OR -> IN`, subquery `ORDER BY`), and `sql-optz-junit` (`@AssertSqlOptzClean`)
- [x] **v0.4.0 Architectural Independence & Pluggable Domain Packs**: Pure-JDK Cache & Parser SPIs (`SqlOptzCache`, `SqlStatementParser`, `SqlParserBackend`), decoupled `sql-optz-micrometer`, CI `PublicApiBoundaryTest`, AST `QueryScopeInfo`/`QueryComplexity`, PostgreSQL `@sqloptz:*` Semantic Tagging + `warmUpTaggedTables()`, `RulePack` SPI (`sql-optz.packs.*`), and `sql-optz-pack-fintech`, `sql-optz-pack-saas`, `sql-optz-pack-ai-sandbox`

## Documentation & Governance

- [Rule Reference](docs/rules.md) | [Security Limitations](docs/limitations.md)
- [Observability, Metrics & Alerting](docs/observability.md) | [Production Rollout Playbook](docs/rollout-playbook.md)
- [Changelog](CHANGELOG.md) | [Security Policy](SECURITY.md) | [Contributing](CONTRIBUTING.md) | [Apache-2.0 License](LICENSE)
