<div align="center">

# db-optz

**Fail-closed SQL security guard, PostgreSQL performance linter, provably-safe SQL rewriter, and async `EXPLAIN (FORMAT JSON)` analyzer for Java 17+ & Spring Boot 3.**

[![CI](https://github.com/wadiobao/db-optz/actions/workflows/ci.yml/badge.svg)](https://github.com/wadiobao/db-optz/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.wadiobao/db-optz-spring-boot-starter?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.wadiobao/db-optz-spring-boot-starter)
[![Javadoc](https://img.shields.io/badge/Javadoc-GitHub%20Pages-0A66C2?logo=openjdk&logoColor=white)](https://wadiobao.github.io/db-optz/)
[![Java](https://img.shields.io/badge/Java-17%2B-ED8B00?logo=openjdk&logoColor=white)](https://adoptium.net/)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-15%20%7C%2016%20%7C%2017-4169E1?logo=postgresql&logoColor=white)](https://www.postgresql.org/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.x-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

**English** | [Tiếng Việt](README.vi.md)

[Quick Start](#quick-start-2-minutes) • [Domain Packs](#pluggable-domain-packs) • [Architecture](#architecture--spi-independence) • [Benchmarks](#performance--memory-footprint) • [Rule Reference](docs/rules.md) • [Demo](#full-stack-demo)

</div>

---

## Why `db-optz`?

Most SQL mistakes slip through code review because ORM-generated queries, bound `?` parameter types, live PostgreSQL indexes, and N+1 loops only exist **at runtime**. `db-optz` wraps your JDBC `DataSource` in-process with **~1.7 µs** overhead and zero network hops:

- **Fail-Closed Security Guards:** Blocks dangerous writes (`DELETE`/`UPDATE` without `WHERE` or tautologies like `1 = 1`), multi-statement injection, non-pure functions (`pg_sleep`, `pg_read_file`), and unparseable SQL *before* reaching PostgreSQL (`SO001`–`SO003`).
- **JDBC-Exclusive Performance Intelligence:** Catches index-breaking implicit type casts (via bound `PreparedStatement` `ParamType`), composite index leftmost-prefix misses, unindexed foreign keys, unbounded reads, N+1 loops, long/`idle in transaction` sessions, and 5 planner-only `EXPLAIN (FORMAT JSON)` signals (never `ANALYZE`).
- **Zero-Literal Observability & Live Kill-Switch:** Logs only SHA-256 query fingerprints (PCI-DSS/GDPR safe), ships structured SIEM JSON audit logs (control-plane & bypass events are never throttled), and supports instant runtime overrides via `/actuator/dboptz` and audited `@DbOptzBypass`.
- **Microkernel + Pluggable Domain Packs:** Add drop-in packs for [Multi-Tenant SaaS](packs/saas/README.md), [AI / Text-to-SQL Sandbox](packs/ai-sandbox/README.md), and [Fintech](packs/fintech/README.md) — configured via YAML or PostgreSQL `COMMENT ON TABLE / COLUMN` (`@dboptz:*`).
- **Shift-Left CI Gate:** Fail Pull Requests automatically on N+1 queries or lint regressions using `@AssertDbOptzClean` (`db-optz-junit`).

```mermaid
flowchart LR
    App["Spring Boot / JDBC App"] --> Proxy["SmartDataSourceProxy\n(~1.7 µs hot path)"]
    Proxy --> Engine["RuleEngine (Fail-Closed Guards + Lints)\n+ Per-Connection N+1 / Tx Monitor"]
    Engine -->|Blocked: SO001–SO003| Reject["SqlGuardViolationException\n(Before DB)"]
    Engine -->|Allowed| PG[("PostgreSQL 15–17")]
    Proxy -.->|Async Non-Blocking| Meta["JdbcMetadataExtractor\n(pg_catalog + @dboptz:* tags)"]
    Proxy -.->|Async 5-Gate Backpressure| Explain["AsyncExplainAnalyzer\n(Planner-only EXPLAIN JSON)"]
```

---

## Quick Start (< 2 Minutes)

### 1. Add the Spring Boot Starter

Available on **Maven Central** (no extra `<repositories>` required):

**Maven**
```xml
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-spring-boot-starter</artifactId>
  <version>0.4.0</version>
</dependency>
```

**Gradle (Kotlin DSL)**
```kotlin
implementation("io.github.wadiobao:db-optz-spring-boot-starter:0.4.0")
```

### 2. Enable in `application.yml`

```yaml
db-optz:
  default-mode: SUGGEST          # OFF | OBSERVE | SUGGEST | ENFORCE
  rules:
    GUARD_MULTI_STATEMENT: ENFORCE
    GUARD_WRITE_WITHOUT_WHERE: ENFORCE
  explain:
    enabled: true                # Planner-only EXPLAIN (FORMAT JSON) — never ANALYZE
    sample-rate: 0.1
```

Every Spring-managed `DataSource` (HikariCP, etc.) is wrapped automatically, while Flyway and Liquibase migrations are auto-unwrapped so startup DDL never fails.

<details>
<summary><strong>View full Spring Boot configuration reference (all options)</strong></summary>

```yaml
db-optz:
  enabled: true
  default-mode: SUGGEST          # OFF | OBSERVE | SUGGEST | ENFORCE
  dry-run: false                 # Log would-be blocks as ENGINE_DRY_RUN without throwing
  read-only: false
  strict-semicolon: true
  rules:
    GUARD_MULTI_STATEMENT: ENFORCE
    GUARD_WRITE_WITHOUT_WHERE: ENFORCE
    GUARD_LONG_TRANSACTION: SUGGEST
  lint:
    large-offset: 1000
    unbounded-select-rows: 100000
    large-in-list: 100
  metadata:
    enabled: true
    cache-ttl: 5m
    warmup-tagged-tables: true   # Bulk pre-load & pin @dboptz:* tables after Flyway/Liquibase migrations
  explain:
    enabled: true
    max-concurrency: 2
    sample-rate: 0.1
    max-per-minute: 30
    dedupe-ttl: 10m
    min-rows-threshold: 1000
    statement-timeout: 500ms
  transaction:
    enabled: true
    n-plus-one-threshold: 10
    max-duration: 5s
    max-statements: 100
  packs:                         # Auto-discovered RulePack modules (add db-optz-pack-* dependency)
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
    max-sql-length: 100000
    parse-timeout: 2s
    cache-max-weight: 8000000
    cache-expire-after-access: 1h
  datasource:
    unwrap-for-migrations: true
    exclude-bean-names: [flywayDataSource, liquibaseDataSource]
```

</details>

---

## Pluggable Domain Packs

Domain rules live in standalone zero-bloat modules (depending **only** on `db-optz-sql-core`) that self-register via `java.util.ServiceLoader` and bind automatically under `db-optz.packs.<id>.*` (with fail-fast validation on duplicate pack IDs, invalid boolean flags, and a startup `WARN` if any registered `GUARD` pack rule is not in `ENFORCE` mode):

| Pack | Artifact | Key Rules | Guide |
|---|---|---|---|
| **Multi-Tenant SaaS** | `db-optz-pack-saas` | `GUARD_TENANT_ISOLATION` (per-instance CTE/subquery/self-join/join enforcement), `GUARD_TENANT_INSERT_REQUIRED` | [packs/saas/README.md](packs/saas/README.md) |
| **AI / Text-to-SQL Sandbox** | `db-optz-pack-ai-sandbox` | `GUARD_AI_SANDBOX` (read-only + outer `LIMIT <= maxRows` + DoS function & catalog block), `GUARD_COMPLEXITY_BUDGET` | [packs/ai-sandbox/README.md](packs/ai-sandbox/README.md) |
| **Fintech & Banking** | `db-optz-pack-fintech` | `GUARD_LEDGER_APPEND_ONLY`, `GUARD_PII_COLUMN_ACCESS` / `LINT_PII_COLUMN_ACCESS` (incl. `TABLE`, `RETURNING *`, whole-row) | [packs/fintech/README.md](packs/fintech/README.md) |

### PostgreSQL Semantic Tagging (`COMMENT ON TABLE / COLUMN`)

Annotate PostgreSQL once so every microservice automatically enforces the right policy without duplicating table lists in YAML (read via `pg_description` with **zero extra catalog round-trips**):

```sql
COMMENT ON TABLE ledger_entries IS 'Immutable ledger @dboptz:append-only';
COMMENT ON TABLE invoices       IS 'Customer invoices @dboptz:tenant-scoped(tenant_id)';
COMMENT ON TABLE plans          IS 'Shared lookup @dboptz:global';
COMMENT ON COLUMN users.ssn     IS 'Tax ID @dboptz:pii';
```

Enable `db-optz.metadata.warmup-tagged-tables: true` to pre-load tagged tables automatically **after Flyway/Liquibase migrations** using **1 connection + 4 bulk catalog queries** (respecting PostgreSQL `search_path`). Tagged tables are **pinned in memory** so security policies never expire or get evicted under cache pressure.

---

## Architecture & SPI Independence

`db-optz` follows a **Two-Tier Polyglot Microkernel (Ports & Adapters)** architecture. All third-party libraries (`JSqlParser`, `Caffeine`, `Micrometer`, `Spring`, vendor JDBC drivers) are sealed behind pure-JDK SPIs and enforced in CI via `KernelBoundaryTest`, `PublicApiBoundaryTest`, and `JdbcProxyBoundaryTest`:

| Module | Role |
|---|---|
| `db-optz-kernel` | Database-agnostic pure-JDK governance kernel (`Mode`, `Severity`, `Finding`, `GuardViolation`, `RuntimeControl`, `OptzBypass`, `Fingerprints`, `FindingPublisher`, `AuditLogListener`, `SemanticTagParser`, `OptzCache` SPI — zero `java.sql.*`, zero `jsqlparser`, zero Spring/Micrometer) |
| `db-optz-sql-core` | Dialect-aware SQL AST parser port (`SqlStatementParser`, `SqlParserBackend`), `SqlDialect` SPI (`GenericSqlDialect`), fail-closed `RuleEngine`, universal guard/lint rules, and `SafeSqlRewriter` |
| `db-optz-jdbc-proxy` | Dialect-agnostic `SmartDataSourceProxy`, non-blocking SWR `JdbcMetadataExtractor` (`MetadataDialect` SPI), `ConnectionTransactionTracker`, and 5-gate `AsyncExplainAnalyzer` (`ExplainDialect` SPI) |
| `db-optz-dialect-postgres` | PostgreSQL provider for `SqlDialect`, `MetadataDialect` (`pg_catalog` + `@dboptz:*` / `@sqloptz:*` bulk warmup), and `ExplainDialect` (`EXPLAIN (FORMAT JSON)` & PG 16+ `GENERIC_PLAN`), registered via `META-INF/services/` |
| `db-optz-mongo` | Native NoSQL MongoDB adapter depending solely on `db-optz-kernel` (`SmartMongoClientProxy`, zero-literal BSON analyzer, Anti-IDOR `OptzTenantContext` verification, AI Sandbox, N+1 tracker, and 5-gate async `QUERY_PLANNER` `COLLSCAN` explain — [nosql/mongo/README.md](nosql/mongo/README.md)) |
| `db-optz-micrometer` | Engine-agnostic Micrometer metrics adapter (`MicrometerOptzMetrics`) depending solely on `db-optz-kernel` |
| `db-optz-pack-*` | Domain rule packs (`fintech`, `saas`, `ai-sandbox`) depending solely on `db-optz-sql-core` |
| `db-optz-spring-boot-starter` | Modular Spring Boot 3 auto-configuration (`DbOptzKernelAutoConfiguration` + `DbOptzSqlAutoConfiguration` + optional `DbOptzMongoAutoConfiguration`), `RulePack` discovery, unified `/actuator/dboptz`, AOP `@DbOptzBypass`, Flyway/Liquibase unwrapping |
| `db-optz-junit` | Engine-agnostic shift-left JUnit 5 extension (`@AssertDbOptzClean`) depending solely on `db-optz-kernel` |

**Built-in Extension Points (zero core modifications):**
- **Custom SQL Dialect (`SqlDialect`, `MetadataDialect`, `ExplainDialect`):** Drop in a dialect JAR via `META-INF/services` or select via `db-optz.dialect`.
- **Custom SQL Parser (`SqlParserBackend`):** Provide a `@Bean SqlParserBackend` or `META-INF/services` entry to plug in `libpg_query` (JNI/FFM).
- **Custom Cache (`OptzCacheFactory`):** Provide a `@Bean OptzCacheFactory` to replace the default Caffeine adapter.
- **Custom Telemetry (`EvaluationMetrics`, `ExplainMetrics`, `GuardListener`):** Implement directly for OpenTelemetry or custom SIEM pipelines.

---

## Core Usage Examples

### Global Error Handling (`@RestControllerAdvice`)

```java
@RestControllerAdvice
public class SqlGuardExceptionHandler {

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<Map<String, Object>> handleSqlGuard(DataAccessException ex) {
        if (ex.getRootCause() instanceof SqlGuardViolationException v) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "code", v.getSQLState(),         // SO001 | SO002 | SO003
                    "rule", v.getRuleId(),
                    "statementId", v.getStatementId(), // safe SHA-256 prefix, never SQL literals
                    "message", v.getMessage()
            ));
        }
        throw ex;
    }
}
```

### Audited Escape Hatch & Live Kill-Switch

`db-optz` intentionally **never** supports SQL comment hints (`/* db-optz:ignore */`) so untrusted input cannot disable guards. Use audited Java/Spring scopes or Actuator instead:

```java
// Programmatic thread-scoped bypass (emits ENGINE_BYPASS to SIEM)
OptzBypass.suppressRules(
        Set.of("GUARD_WRITE_WITHOUT_WHERE"),
        "JIRA-1420: nightly staging buffer cleanup",
        () -> jdbcTemplate.update("DELETE FROM staging_import_buffer")
);

// Or Spring AOP annotation (requires spring-boot-starter-aop)
@DbOptzBypass(rules = {"GUARD_WRITE_WITHOUT_WHERE"}, reason = "JIRA-1420: staging cleanup")
public void purgeStagingBuffer() {
    jdbcTemplate.update("DELETE FROM staging_import_buffer");
}
```

```bash
# Inspect live status & parser cache stats
curl -s http://localhost:8080/actuator/dboptz

# Emergency kill-switch or single-rule downgrade (zero restart, SIEM-audited)
curl -X POST http://localhost:8080/actuator/dboptz -H "Content-Type: application/json" -d '{"enabled": false}'
curl -X POST http://localhost:8080/actuator/dboptz -H "Content-Type: application/json" -d '{"ruleId": "GUARD_WRITE_WITHOUT_WHERE", "mode": "OBSERVE"}'
```

> [!WARNING]
> **Security — Lock down `/actuator/dboptz` in production:** Anyone who can invoke `POST /actuator/dboptz` can disable database guards globally (`{"enabled": false}`) or downgrade rules to `OBSERVE`. Never expose this endpoint on public ingress: restrict it with **Spring Security** (admin/SRE role only, e.g. `EndpointRequest.to("dboptz")`) and/or isolate Actuator on an internal management port (`management.server.port=8081`, `management.server.address=127.0.0.1`).

### Shift-Left CI Gate (`db-optz-junit`)

```java
@SpringBootTest(properties = "db-optz.testing.record-findings=true")
class OrderServiceIT {

    @Test
    @AssertDbOptzClean(failOnRules = {"LINT_SELECT_STAR"})
    void listOrdersHasNoNPlusOneOrImplicitCasts() {
        orderService.listRecentOrders(42L);
    }
}
```

<details>
<summary><strong>More examples: Plain Java / JDBC integration &amp; SafeSqlRewriter</strong></summary>

#### Plain Java / JDBC (No Spring Boot)

```java
DataSource rawDs = createHikariDataSource();

SqlStatementParser parser = CachingSqlParser.create(ParserConfig.defaults());
JdbcMetadataExtractor metadata = JdbcMetadataExtractor.nonBlocking(rawDs, Duration.ofMinutes(5), 1_000L);
metadata.warmUpTaggedTables();

RuleEngine engine = new RuleEngine(
        parser,
        new RuleRegistry(RulePresets.allRecommended()),
        new ModeResolver(Mode.SUGGEST, Map.of(
                "GUARD_MULTI_STATEMENT", Mode.ENFORCE,
                "GUARD_WRITE_WITHOUT_WHERE", Mode.ENFORCE
        )),
        Clock.systemUTC(),
        false,
        metadata
);

FindingPublisher publisher = new FindingPublisher(
        Severity.INFO, Duration.ofMinutes(1), List.of(new AuditLogListener(Severity.ERROR)));

DataSource guardedDs = new SmartDataSourceProxy(rawDs, engine, publisher);
```

#### Opt-In Safe SQL Rewriter (`SafeSqlRewriter`)

Verified by PostgreSQL differential tests (`DifferentialRewriteIT`):
- Expands `SELECT *` / `alias.*` in exact `attnum` order when `SchemaMetadata` is complete.
- Rewrites `NOT IN` -> `NOT EXISTS` only when both sides are proven `NOT NULL` and no `OUTER JOIN` is present.
- Collapses `col = v1 OR col = v2 ...` into `col IN (v1, v2, ...)`.
- Strips redundant subquery `ORDER BY` (preserving `LIMIT`/`OFFSET`, `DISTINCT`, `FOR UPDATE`, `?` params, and `string_agg`/`array_agg`).

```java
SafeSqlRewriter rewriter = new SafeSqlRewriter();
RewriteResult result = rewriter.rewrite(
        "SELECT id FROM users WHERE id NOT IN (SELECT user_id FROM orders)",
        metadata,
        RewriteOptions.allSafe());
```

</details>

---

## Performance & Memory Footprint

Measured with **JMH 1.37** on **JDK 17.0.12 (HotSpot 64-Bit)** on a 2-table PostgreSQL `JOIN` query (warm summary cache):

| Benchmark | Avg | p50 | p95 | p99 | Scope |
|---|---|---|---|---|---|
| `rawPreparedStatementBaseline` | `0.004 µs` | `<0.10 µs` | `0.10 µs` | `0.10 µs` | Raw JDBC baseline |
| `parseCacheHit` | `0.064 µs` | `0.10 µs` | `0.20 µs` | `1.10 µs` | Warm summary cache lookup |
| `runtimeKillSwitchDisabled` | `0.213 µs` | `0.20 µs` | `0.40 µs` | `0.50 µs` | Kill-switch pass-through |
| `evaluateFullRulePackCached` | `1.17 µs` | `1.10 µs` | `2.60 µs` | `3.10 µs` | Full rule pack on cached summary |
| `proxyPreparedStatementExecute` | `1.69 µs` | `1.50 µs` | `3.40 µs` | `3.70 µs` | Full JDBC proxy + `ParamHints` + rules |
| `parseCacheMiss` | `392.5 µs` | `354.3 µs` | `547.8 µs` | `1,028.6 µs` | Cold parse (once per distinct SQL template) |

**Cache Heap Footprint (`CacheMemoryEstimator` — AST nodes discarded immediately after single-pass analysis):**
- `1,000` distinct templates: **1.32 MB** (~1.39 KB/entry)
- `10,000` distinct templates: **12.36 MB** (~1.30 KB/entry)

---

## Built-in Rules Overview

See [docs/rules.md](docs/rules.md) for full rule semantics, modes, and configuration.

| Category | Rules |
|---|---|
| **Core Guards (`GUARD`)** | `GUARD_MULTI_STATEMENT`, `GUARD_READ_ONLY`, `GUARD_TABLE_COLUMN_ALLOWLIST`, `GUARD_WRITE_WITHOUT_WHERE` |
| **Core Lints (`LINT`)** | `LINT_SELECT_STAR`, `LINT_LEADING_WILDCARD`, `LINT_LARGE_OFFSET`, `LINT_FUNCTION_ON_INDEXED_COLUMN`, `LINT_IMPLICIT_TYPE_CAST`, `LINT_INDEX_LEFTMOST_PREFIX`, `LINT_UNBOUNDED_SELECT`, `LINT_UNINDEXED_FOREIGN_KEY`, `LINT_LARGE_IN_LIST` |
| **JDBC Lifecycle** | `LINT_N_PLUS_ONE`, `GUARD_LONG_TRANSACTION` |
| **Async EXPLAIN** | `EXPLAIN_SEQ_SCAN`, `EXPLAIN_HIGH_COST_SORT`, `EXPLAIN_NESTED_LOOP_HIGH_ROWS`, `EXPLAIN_INEFFICIENT_INDEX_FILTER`, `EXPLAIN_STALE_STATS` |
| **Domain Packs** | [Fintech](packs/fintech/README.md) (`GUARD_LEDGER_APPEND_ONLY`, `PII`), [SaaS](packs/saas/README.md) (`GUARD_TENANT_ISOLATION`, `GUARD_TENANT_INSERT_REQUIRED`), [AI Sandbox](packs/ai-sandbox/README.md) (`GUARD_AI_SANDBOX`, `GUARD_COMPLEXITY_BUDGET`) |

---

## Full-Stack Demo

Launch PostgreSQL 16 + Spring Boot 3 backend + Next.js interactive console in one command:

```bash
cd demo
docker compose up --build
```

- **Dashboard:** http://localhost:3000 (live guard/lint/EXPLAIN scenarios, SQL Playground, `SafeSqlRewriter` diff, real-time Findings & SIEM JSON stream)
- **Backend API:** http://localhost:8080

---

## Build & Verification

Requires **Java 17+**:

```bash
./mvnw -B test        # Unit, property-based & architectural boundary tests (no Docker needed)
./mvnw -B verify      # Full suite including PostgreSQL Testcontainers & DifferentialRewriteIT
./mvnw -B -Pbenchmark -pl benchmarks -am -DskipTests package && java -jar benchmarks/target/benchmarks.jar
```

## Documentation & Governance

- [Rule Reference](docs/rules.md) • [Security Limitations](docs/limitations.md)
- [Observability, Metrics & Alerting](docs/observability.md) • [Production Rollout Playbook](docs/rollout-playbook.md)
- [Changelog](CHANGELOG.md) • [Security Policy](SECURITY.md) • [Contributing](CONTRIBUTING.md) • [Apache-2.0 License](LICENSE)
