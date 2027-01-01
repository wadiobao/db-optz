<div align="center">

# db-optz

**Polyglot in-process database firewall, runtime Anti-IDOR guard, performance linter, provably-safe SQL rewriter, and async `EXPLAIN` analyzer for PostgreSQL & MongoDB on Java 17+ / Spring Boot 3.**

[![CI](https://github.com/wadiobao/db-optz/actions/workflows/ci.yml/badge.svg)](https://github.com/wadiobao/db-optz/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.wadiobao/db-optz-spring-boot-starter?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.wadiobao/db-optz-spring-boot-starter)
[![Javadoc](https://img.shields.io/badge/Javadoc-GitHub%20Pages-0A66C2?logo=openjdk&logoColor=white)](https://wadiobao.github.io/db-optz/)
[![Java](https://img.shields.io/badge/Java-17%2B-ED8B00?logo=openjdk&logoColor=white)](https://adoptium.net/)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-15%20%7C%2016%20%7C%2017-4169E1?logo=postgresql&logoColor=white)](https://www.postgresql.org/)
[![MongoDB](https://img.shields.io/badge/MongoDB-5%20%7C%206%20%7C%207%20%7C%208-00684A?logo=mongodb&logoColor=white)](https://www.mongodb.com/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.x-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

**English** | [Tiếng Việt](README.vi.md)

[Quick Start](#quick-start-2-minutes) • [Query Optimization](#query-optimization-suite--what-db-optz-optimizes) • [MongoDB NoSQL](#mongodb-nosql-governance) • [Anti-IDOR](#runtime-anti-idor-across-sql--mongodb) • [Domain Packs](#pluggable-domain-packs) • [Architecture](#architecture--spi-independence) • [Benchmarks](#performance--memory-footprint) • [Rule Reference](docs/rules.md) • [Demo](#full-stack-polyglot-demo)

</div>

---

## Why `db-optz`?

Most dangerous database bugs slip past static analysis and code review because ORM-generated SQL, bound JDBC `?` parameter types, MongoDB lazy `FindIterable` pipelines, live indexes, and N+1 loops only exist **at runtime**. `db-optz` intercepts queries in-process at the driver layer (`SmartDataSourceProxy` for JDBC **~1.7 µs**, `SmartMongoClientProxy` for MongoDB) with **zero network hops**:

- **Polyglot Fail-Closed Security (SQL & NoSQL):** Blocks unscoped/tautological writes (`1 = 1`, `$or: [..., {$nor: []}]`), multi-statement SQL injection, MongoDB server-side JS (`$where`, `$function`, `$accumulator`), pre-codec BSON DAG/depth DoS, and unparseable syntax *before* a single byte hits PostgreSQL or MongoDB (`GuardViolation`).
- **Runtime Cross-DB Anti-IDOR (`OptzTenantContext`):** Bind the authenticated tenant once per HTTP request; `db-optz` verifies bound JDBC `?` parameters (including `addBatch()`), PostgreSQL literals (via SHA-256 hashes), and MongoDB BSON filters/inserts/updates in-place with **zero raw literals logged**.
- **Driver-Exclusive Performance Intelligence:** Catches non-sargable arithmetic/casts (`price * 2 > ?`, `id::text = ?`), JDBC parameter & cross-family JOIN-key implicit type casts (`ParamType` & `JoinKeyPair` vs `pg_attribute`), composite index leftmost-prefix misses, unindexed foreign keys, `IN`-list plan-cache thrashing (`LINT_PLAN_CACHE_IN_LIST_THRASHING`), unanchored/`i`/`m` MongoDB `$regex`, deep `OFFSET`/`.skip()`, N+1 loops (both SQL & MongoDB), long/`idle in transaction` sessions, and planner-only async `EXPLAIN` (`EXPLAIN (FORMAT JSON)` on PostgreSQL with ESR/covering `INCLUDE` DDL synthesis & `work_mem` disk-spill detection + 5-gate `QUERY_PLANNER` across Classic/SBE/Sharded/Aggregate with ESR & covered `_id: 0` advice on MongoDB 5–8).
- **Zero-Literal Observability & Unified Live Control Plane:** Emits only SHA-256 query/BSON shape fingerprints (PCI-DSS/GDPR safe), structured SIEM JSON audit streams, and one unified `/actuator/dboptz` kill-switch / dry-run / per-rule override endpoint covering **both SQL and MongoDB** (write mutations disabled by default via `db-optz.actuator.allow-write=false`).
- **Microkernel + Pluggable Domain Packs:** Drop in [Multi-Tenant SaaS](packs/saas/README.md), [AI / Text-to-SQL Sandbox](packs/ai-sandbox/README.md), [Fintech](packs/fintech/README.md), and [MongoDB NoSQL](nosql/mongo/README.md) — plus Shift-Left CI enforcement with `@AssertDbOptzClean` (`db-optz-junit`).

```mermaid
flowchart LR
    App["Spring Boot / Java App\n(OptzTenantContext · OptzBypass)"] --> SQLP["SmartDataSourceProxy\n(JDBC · ~1.7 µs)"]
    App --> MongoP["SmartMongoClientProxy\n(5-Tier Lazy Gate)"]
    SQLP --> SQLE["SQL RuleEngine + Packs\n+ Per-Connection N+1 / Tx"]
    MongoP --> MongoE["MongoRuleEngine (10 Core + Packs)\n+ Pre-Codec DoS + BSON Shape"]
    SQLE -->|Blocked| Reject["GuardViolation\n(Before DB · 0 I/O)"]
    MongoE -->|Blocked| Reject
    SQLE -->|Allowed| PG[("PostgreSQL 15–17")]
    MongoE -->|Allowed| MG[("MongoDB 5–8")]
    SQLE -.-> Kernel["db-optz-kernel (Pure JDK)\nRuntimeControl (/actuator/dboptz) · SIEM · Micrometer"]
    MongoE -.-> Kernel
```

---

## Quick Start (< 2 Minutes)

### 1. Pick Your Plugins (Two-Axis Plugin Architecture)

`db-optz-spring-boot-starter` is a **pure-kernel starter** (0 SQL/JSqlParser, 0 MongoDB, 0 Domain Packs). Pick only the **Database Plugin(s)** and optional **Domain Pack(s)** your service uses:

| Scenario | Dependencies to Add |
|---|---|
| **PostgreSQL only** (zero MongoDB) | `db-optz-spring-boot-starter` + `db-optz-dialect-postgres` |
| **MongoDB only** (zero SQL / JSqlParser) | `db-optz-spring-boot-starter` + `db-optz-mongo` |
| **Polyglot (PostgreSQL + MongoDB)** | `db-optz-spring-boot-starter` + `db-optz-dialect-postgres` + `db-optz-mongo` |
| **+ Optional Domain Packs** (auto-discovered via `ServiceLoader`) | `db-optz-pack-saas` (SQL + Mongo), `db-optz-pack-ai-sandbox` (SQL + Mongo), `db-optz-pack-optimizer` (SQL + Mongo), `db-optz-pack-fintech` (SQL) |

**Maven (PostgreSQL Example)**
```xml
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-spring-boot-starter</artifactId>
  <version>0.5.0-SNAPSHOT</version>
</dependency>
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-dialect-postgres</artifactId>
  <version>0.5.0-SNAPSHOT</version>
</dependency>
```

**Gradle (Kotlin DSL)**
```kotlin
implementation("io.github.wadiobao:db-optz-spring-boot-starter:0.5.0-SNAPSHOT")
implementation("io.github.wadiobao:db-optz-dialect-postgres:0.5.0-SNAPSHOT")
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

## Query Optimization Suite — What `db-optz` Optimizes

Beyond security firewalls, `db-optz` acts as a **runtime query optimizer advisor & provably-safe SQL rewriter** across **5 optimization pillars** for **PostgreSQL 15–17**, **Hibernate / Spring Data JPA**, and **MongoDB 5–8** — combining single-pass AST/BSON analysis, background catalog/statistics metadata (`pg_index`, `pg_stats`, `SHOW work_mem`), and planner-only async `EXPLAIN`:

| Pillar | PostgreSQL 15–17 & Hibernate/JPA | MongoDB 5–8 |
|---|---|---|
| **1. Index Design & ESR DDL Synthesis** | • Catches non-sargable functions/arithmetic/casts (`LOWER(email)`, `price * 2 > ?`, `id::text = ?`), JDBC parameter & cross-family `JOIN` type mismatches, composite leftmost-prefix misses, mixed-direction `ORDER BY` (`ASC, DESC`), `ILIKE` without `pg_trgm`, skewed partial-index candidates (`pg_stats` MCV `< 5%`), and cross-table `OR`.<br>• Auto-synthesizes **ESR (`Equality → Sort → Range`) + Covering `INCLUDE (...)`** `CREATE INDEX CONCURRENTLY` DDL respecting PostgreSQL's 2,704-byte/TOAST limit, HOT-update caveat, 63-byte `NAMEDATALEN`, and partitioned parents (`ON ONLY`). | • Catches unanchored/`i`/`m` `$regex` breaking B-tree bounds, `COLLSCAN`, and in-memory `SORT` over `IXSCAN` (`MONGO_OPT_ESR_VIOLATION`).<br>• Auto-synthesizes `db.<coll>.createIndex(...)` strictly following MongoDB **ESR** (placing multi-value `$in` after `Sort`). |
| **2. JOIN & Fan-Out Optimization** | • Detects unindexed foreign keys, **multi 1:N fan-out JOINs** (Hibernate 2× `JOIN FETCH` $N \times M$ explosion), non-strict outer-join `WHERE` predicates (`COALESCE`/`CASE` blocking `reduce_outer_joins`), Spring Data `COUNT(DISTINCT)` + `LEFT JOIN` traps, and unused `LEFT JOIN`s. | • Detects `$lookup` on non-`_id` `foreignField` (`MONGO_OPT_UNINDEXED_LOOKUP`) and late root `$match` placed after `$lookup`/`$unwind`/`$group` (`MONGO_OPT_STAGE_ORDER`). |
| **3. Subquery & CTE Optimization** | • Catches correlated scalar subqueries in `SELECT` (SQL-level N+1 `SubPlan`), nullable `NOT IN (SELECT ...)` 3VL traps, `AS MATERIALIZED` / multi-ref CTE fences, `(SELECT COUNT(*) ...) > 0`, non-aggregate `HAVING`, and deduplicating `UNION`. | • Catches pipeline-only `$lookup` lacking a stage-0 `$match` and `$facet` without a prior `$match` (index-blind fan-out). |
| **4. Field Selection & Payload Reduction** | • Flags `SELECT *`, **Covering Index opportunities** (`Index Scan` → `Index Only Scan`), **TOAST wide-row columns** (`text`/`jsonb`/`bytea`, `avg_width > 512B`) in multi-row ORM list queries, and redundant `SELECT DISTINCT` (respecting PG 15+ `UNIQUE NULLS NOT DISTINCT`). | • Detects **missing `_id: 0`** preventing `PROJECTION_COVERED` index-only scans (suppressing non-coverable multikey indexes), missing `.projection(...)`, and late `$project` after `$lookup`. |
| **5. Runtime ORM Killers & Provably-Safe Rewriter** | • Catches **Hibernate `HHH90003004` in-memory pagination**, **N+1 loops**, **`IN`-list plan-cache thrashing** (`>= 10` arities/60s), **deep `OFFSET`** (generating Keyset Pagination templates), long/`idle in transaction` sessions, and **`work_mem` temp-file disk spills** (`EXPLAIN_DISK_SPILL_RISK`).<br>• **`SafeSqlRewriter`** applies **11 mathematically-proven rewrites** (preserving 3VL `NULL`, bag cardinality, column labels, and JDBC `?` order — e.g. `SCALAR_COUNT_TO_EXISTS`, `COALESCE_NOT_NULL_ELIMINATION`, `SARGABLE_DATE_FUNC_REWRITE` on `date`/`timestamp`, `REDUNDANT_DISTINCT_ELIMINATION`, `UNION_TO_UNION_ALL_DISJOINT`, `HAVING_PUSHDOWN_TO_WHERE`, `LEFT_JOIN_TO_INNER_JOIN`). | • Catches deep `.skip(N)` pagination, session/scope **N+1 loops**, and runs 5-gate backpressure `QUERY_PLANNER` explain across Classic, SBE (6–8), Sharded, and Aggregate plans. |

> **Zero-False-Positive Planner Awareness:** Built specifically around modern engine internals — never warns on single-column `ORDER BY col DESC` (free PG backward index scan), single-ref CTEs (auto-inlined in PG 12–17), `int4 = int8` / `varchar = text` JOINs, indexed single-table `BitmapOr`, `timestamptz` date-function rewrites, MongoDB 5–8 `$sort → $match` hoisting, or concise `localField + foreignField + pipeline` `$lookup`. Enable the 23 deep advisory rules anytime via `db-optz-pack-optimizer` (`db-optz.packs.optimizer.enabled: true`) — see [packs/optimizer/README.md](packs/optimizer/README.md).

---

## MongoDB NoSQL Governance

Add `db-optz-mongo` alongside `db-optz-spring-boot-starter` — **zero SQL, zero `jsqlparser`, zero JDBC** pulled in. Add `db-optz-pack-saas` / `db-optz-pack-ai-sandbox` only if you want Multi-Tenant Anti-IDOR or AI Sandbox guards on MongoDB (auto-discovered via `MongoRulePack` SPI; enabling them in YAML without the pack JAR fails fast at startup):

```xml
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-spring-boot-starter</artifactId>
  <version>0.5.0-SNAPSHOT</version>
</dependency>
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-mongo</artifactId>
  <version>0.5.0-SNAPSHOT</version>
</dependency>
<!-- Optional polyglot domain packs -->
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-pack-saas</artifactId>
  <version>0.5.0-SNAPSHOT</version>
</dependency>
```

```yaml
db-optz:
  rules:
    MONGO_GUARD_EMPTY_FILTER_WRITE: ENFORCE
    MONGO_GUARD_NO_SERVER_JS: ENFORCE
    MONGO_GUARD_TENANT_ISOLATION: ENFORCE
    MONGO_GUARD_AI_SANDBOX: ENFORCE
  mongo:
    enabled: true
    tenant:
      enabled: true
      tenant-field: tenantId
      verify-tenant-context: true
      tenant-collections: [customer_profiles, orders]
    ai-sandbox:
      enabled: true
      max-rows: 100
      denied-fields: [passwordHash, apiSecret, "*_secret", "*_token"]
    explain:
      enabled: true
      sample-rate: 0.1           # 5-gate async QUERY_PLANNER (Classic / SBE / Sharded / Aggregate)
```

See [nosql/mongo/README.md](nosql/mongo/README.md) for the full core MongoDB & `MongoRulePack` SPI reference.

---

## Runtime Anti-IDOR Across SQL & MongoDB

Static/structural checks prove that `WHERE tenant_id = ?` or `{ tenantId: ? }` is present, but cannot stop horizontal IDOR when Tenant A binds Tenant B's ID. Bind `OptzTenantContext` once in your auth filter — it protects **both PostgreSQL and MongoDB simultaneously** without ever logging raw tenant values:

```java
@Component
public class TenantContextFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        try (OptzTenantContext.Scope ignored = OptzTenantContext.open(resolveTenantFromJwt(req))) {
            chain.doFilter(req, res);
        }
    }
}
```

---

## Pluggable Domain Packs (Polyglot SPI)

Domain rules live in standalone zero-bloat modules (with `<optional>true</optional>` adapters for SQL and/or MongoDB so adding a pack never pulls in an unused database engine). They self-register via `java.util.ServiceLoader` (`RulePack` + `MongoRulePack`) with fail-fast startup checks:

| Pack | Artifact | Engines | Key Rules | Guide |
|---|---|---|---|---|
| **Multi-Tenant SaaS** | `db-optz-pack-saas` | SQL + MongoDB | `GUARD_TENANT_ISOLATION`, `GUARD_TENANT_INSERT_REQUIRED`, `MONGO_GUARD_TENANT_ISOLATION`, `MONGO_GUARD_TENANT_INSERT_REQUIRED` | [packs/saas/README.md](packs/saas/README.md) |
| **AI / Text-to-Query Sandbox** | `db-optz-pack-ai-sandbox` | SQL + MongoDB | `GUARD_AI_SANDBOX`, `GUARD_COMPLEXITY_BUDGET`, `MONGO_GUARD_AI_SANDBOX` | [packs/ai-sandbox/README.md](packs/ai-sandbox/README.md) |
| **Fintech & Banking** | `db-optz-pack-fintech` | SQL | `GUARD_LEDGER_APPEND_ONLY`, `GUARD_PII_COLUMN_ACCESS` / `LINT_PII_COLUMN_ACCESS`, `GUARD_BALANCE_ATOMIC_UPDATE`, `GUARD_PII_BULK_EXPORT`, `AUDIT_PII_READ` | [packs/fintech/README.md](packs/fintech/README.md) |
| **Query Optimizer Suite** | `db-optz-pack-optimizer` | SQL + MongoDB | 17 SQL/PG/Hibernate rules (`OPT_MIXED_DIRECTION_ORDER_BY`, `OPT_MULTI_ONE_TO_MANY_FANOUT_JOIN`, `OPT_CORRELATED_SELECT_SUBQUERY`, `OPT_TOAST_COLUMN_IN_LIST_QUERY`, `LINT_HIBERNATE_IN_MEMORY_PAGINATION`, ...) + 6 MongoDB rules (`MONGO_OPT_UNINDEXED_LOOKUP`, `MONGO_OPT_STAGE_ORDER`, `MONGO_OPT_FACET_NO_PRIOR_MATCH`, ...) | [packs/optimizer/README.md](packs/optimizer/README.md) |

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
| `db-optz-mongo` | Native NoSQL MongoDB plugin depending solely on `db-optz-kernel` (`SmartMongoClientProxy`, 10 universal guards/lints, `MongoRulePack` SPI, zero-literal BSON analyzer, N+1 tracker, and 5-gate async `QUERY_PLANNER` `COLLSCAN`/ESR/covered explain — [nosql/mongo/README.md](nosql/mongo/README.md)) |
| `db-optz-micrometer` | Engine-agnostic Micrometer metrics adapter (`MicrometerOptzMetrics`) depending solely on `db-optz-kernel` |
| `db-optz-pack-*` | Polyglot domain pack plugins (`saas` SQL+Mongo, `ai-sandbox` SQL+Mongo, `fintech` SQL) using `<optional>true</optional>` engine bridges |
| `db-optz-spring-boot-starter` | Pure-kernel Spring Boot 3 starter (`db-optz-kernel` + `db-optz-micrometer` only; `DbOptzKernelAutoConfiguration` + optional `DbOptzSqlAutoConfiguration` + optional `DbOptzMongoAutoConfiguration`), `RulePack` / `MongoRulePack` discovery, unified `/actuator/dboptz`, AOP `@DbOptzBypass`, Flyway/Liquibase unwrapping |
| `db-optz-junit` | Engine-agnostic shift-left JUnit 5 extension (`@AssertDbOptzClean`) depending solely on `db-optz-kernel` |

**Built-in Extension Points (zero core modifications):**
- **Custom SQL Dialect (`SqlDialect`, `MetadataDialect`, `ExplainDialect`):** Drop in a dialect JAR via `META-INF/services` or select via `db-optz.dialect`.
- **Custom SQL Parser (`SqlParserBackend`):** Provide a `@Bean SqlParserBackend` or `META-INF/services` entry to plug in `libpg_query` (JNI/FFM).
- **Custom Cache (`OptzCacheFactory`):** Provide a `@Bean OptzCacheFactory` to replace the default Caffeine adapter.
- **Custom Telemetry (`EvaluationMetrics`, `ExplainMetrics`, `GuardListener`):** Implement directly for OpenTelemetry or custom SIEM pipelines.

---

## Core Usage Examples

### Global Error Handling (`@RestControllerAdvice` — Unified SQL + MongoDB)

Both `SqlGuardViolationException` and `MongoGuardViolationException` implement `GuardViolation`:

```java
@RestControllerAdvice
public class DbGuardExceptionHandler {

    @ExceptionHandler({DataAccessException.class, MongoGuardViolationException.class})
    public ResponseEntity<Map<String, Object>> handleDbGuard(Exception ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof GuardViolation v) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                        "engine", v.getEngine(),           // "sql" | "mongodb"
                        "rule", v.getRuleId(),
                        "statementId", v.getStatementId(), // safe SHA-256 fingerprint, never literals
                        "message", cur.getMessage()
                ));
            }
            cur = cur.getCause();
        }
        throw (ex instanceof RuntimeException re) ? re : new RuntimeException(ex);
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
> **Security — Lock down `/actuator/dboptz` in production:** Mutating `POST /actuator/dboptz` operations are **disabled by default** (`db-optz.actuator.allow-write: false`) so accidental Actuator exposure never opens a kill-switch. When enabling `allow-write: true`, restrict `/actuator/dboptz` with **Spring Security** (admin/SRE role via `EndpointRequest.to("dboptz")`) and/or isolate Actuator on an internal management port (`management.server.port=8081`, `management.server.address=127.0.0.1`).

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

#### Opt-In Safe SQL Rewriter (`SafeSqlRewriter` — 11 Provably-Safe Rewrites)

Verified by PostgreSQL differential tests (`DifferentialRewriteIT`) preserving SQL 3VL (`NULL`),
bag cardinality, output column labels, and JDBC `?` positional parameter order (with recursion
depth cap `64` and fail-safe fallback):
- `SELECT_STAR_EXPANSION`: expands `SELECT *` / `alias.*` in exact `attnum` order when `SchemaMetadata` is complete.
- `NOT_IN_TO_NOT_EXISTS`: rewrites `NOT IN` -> `NOT EXISTS` only when both sides are proven `NOT NULL` and no `OUTER JOIN` is present.
- `OR_CHAIN_TO_IN`: collapses `col = v1 OR col = v2 ...` into `col IN (v1, v2, ...)`.
- `REDUNDANT_SUBQUERY_ORDER_BY`: strips redundant subquery `ORDER BY` (preserving `LIMIT`/`OFFSET`, `DISTINCT`, `FOR UPDATE`, `?` params, and `string_agg`/`array_agg`).
- `SCALAR_COUNT_TO_EXISTS` *(since 0.6.0)*: rewrites `(SELECT COUNT(*)/COUNT(1) FROM ...) > 0` / `= 0` (without `GROUP BY`/`HAVING`) into `[NOT] EXISTS (SELECT 1 FROM ...)`.
- `COALESCE_NOT_NULL_ELIMINATION` *(since 0.6.0)*: simplifies `COALESCE(col, fallback...)` -> `col` on `NOT NULL` columns outside outer-join nullable sides (no `?`, no functions, no type-widening/integer overflow, preserving unaliased `SELECT` labels).
- `SARGABLE_DATE_FUNC_REWRITE` *(since 0.6.0)*: rewrites `EXTRACT(YEAR FROM d) = YYYY` (`date`/`timestamp without time zone`) and `DATE_TRUNC('day'|'month'|'year', ts) = <midnight>` (`timestamp without time zone` only — **strictly forbidden on `timestamptz`** and PG implicit-tz casts) into half-open `[start, end)` ranges.
- `REDUNDANT_DISTINCT_ELIMINATION` *(since 0.6.0)*: strips `SELECT DISTINCT` when projected columns cover a `PK` or `NOT NULL` / PG 15+ `UNIQUE NULLS NOT DISTINCT` key on a single table or 1:1/N:1 unique equi-join chain (never `DISTINCT ON` or SRFs).
- `UNION_TO_UNION_ALL_DISJOINT` *(since 0.6.0)*: converts `UNION` -> `UNION ALL` only when **both** intra-branch uniqueness and inter-branch disjointness are mathematically proven.
- `HAVING_PUSHDOWN_TO_WHERE` *(since 0.6.0)*: pushes literal-only non-aggregate `HAVING` conjuncts on plain `GROUP BY` columns into `WHERE` (parenthesizing `OR`, skipping `GROUPING SETS`/`ROLLUP`/`CUBE` and JDBC `?` params).
- `LEFT_JOIN_TO_INNER_JOIN` *(since 0.6.0)*: converts `LEFT JOIN` -> `INNER JOIN` on top-level `AND` strictly null-rejecting `WHERE` predicates (never `IS NULL`, `COALESCE`, `IS DISTINCT FROM`, `OR`, or `NOT IN (SELECT ...)`).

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
| **JDBC Lifecycle** | `LINT_N_PLUS_ONE`, `LINT_PLAN_CACHE_IN_LIST_THRASHING`, `GUARD_LONG_TRANSACTION` |
| **Async EXPLAIN** | `EXPLAIN_SEQ_SCAN`, `EXPLAIN_HIGH_COST_SORT`, `EXPLAIN_NESTED_LOOP_HIGH_ROWS`, `EXPLAIN_INEFFICIENT_INDEX_FILTER`, `EXPLAIN_STALE_STATS`, `EXPLAIN_DISK_SPILL_RISK`, `OPT_COVERING_INDEX_OPPORTUNITY` |
| **Domain Packs** | [Fintech](packs/fintech/README.md) (`GUARD_LEDGER_APPEND_ONLY`, `PII`), [SaaS](packs/saas/README.md) (`GUARD_TENANT_ISOLATION` + Anti-IDOR, `GUARD_TENANT_INSERT_REQUIRED`), [AI Sandbox](packs/ai-sandbox/README.md) (`GUARD_AI_SANDBOX`, `GUARD_COMPLEXITY_BUDGET`), [Query Optimizer](packs/optimizer/README.md) (17 SQL + 6 MongoDB deep advisory rules) |
| **MongoDB NoSQL (`db-optz-mongo`)** | [13 MongoDB Rules](nosql/mongo/README.md): `MONGO_GUARD_EMPTY_FILTER_WRITE`, `MONGO_GUARD_NO_SERVER_JS`, `MONGO_GUARD_TENANT_ISOLATION` (+ Anti-IDOR), `MONGO_GUARD_TENANT_INSERT_REQUIRED`, `MONGO_GUARD_READ_ONLY`, `MONGO_GUARD_AI_SANDBOX`, `MONGO_LINT_UNANCHORED_REGEX`, `MONGO_LINT_LARGE_SKIP`, `MONGO_LINT_N_PLUS_ONE`, `MONGO_LINT_COLLSCAN`, `MONGO_LINT_IN_MEMORY_SORT`, `MONGO_OPT_ESR_VIOLATION`, `MONGO_OPT_UNCOVERED_MISSING_ID_EXCLUSION` |

---

## Full-Stack Polyglot Demo

Interactive bilingual (**VI / EN**) workbench demonstrating **20 live scenarios** across **Hibernate ORM, Spring Data JPA, Native SQL, Raw JDBC, and MongoDB 7/8**, featuring 1-click quick tours, live `OptzTenantContext` Anti-IDOR switching (`Tenant 1 ↔ Tenant 2`), inline rule mode & `Dry-Run` controls, Before/After impact comparison, polyglot Schema Explorer, and `SafeSqlRewriter` Playground.

- **Mode 1 — Reuse existing host PostgreSQL & MongoDB (default, 0 new DB Docker images):**
  ```bash
  cd demo
  cp .env.example .env   # set your local DB credentials; auto-seeds schema & collections on first boot
  docker compose up --build
  ```
- **Mode 2 — Self-contained isolated DB containers (`postgres:16-alpine` + `mongo:7`):**
  ```bash
  cd demo
  docker compose -f docker-compose.yml -f docker-compose.local-db.yml up --build
  ```

- **Dashboard:** http://localhost:3000 • **Backend API:** http://localhost:8080 • See [demo/README.md](demo/README.md)

---

## Build & Verification

Requires **Java 17+**:

```bash
./mvnw -B test        # Unit, property-based & architectural boundary tests (no Docker needed)
./mvnw -B verify      # Full suite including PostgreSQL Testcontainers & DifferentialRewriteIT
./mvnw -B -Pbenchmark -pl benchmarks -am -DskipTests package && java -jar benchmarks/target/benchmarks.jar
```

## Documentation & Governance

- [Rule Reference](docs/rules.md) • [Query Optimization Guide](docs/query-optimization.md) • [Security Limitations](docs/limitations.md)
- [Observability, Metrics & Alerting](docs/observability.md) • [Production Rollout Playbook](docs/rollout-playbook.md)
- [Changelog](CHANGELOG.md) • [Security Policy](SECURITY.md) • [Contributing](CONTRIBUTING.md) • [Apache-2.0 License](LICENSE)
