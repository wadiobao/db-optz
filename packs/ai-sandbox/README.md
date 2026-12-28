# `sql-optz-pack-ai-sandbox`

**Fail-closed SQL execution sandbox for LLM-generated (Text-to-SQL) and untrusted BI queries on PostgreSQL & Spring Boot 3.**

> Part of [`sql-optz`](../../README.md) • Zero extra runtime dependencies beyond `sql-optz-core` • Auto-discovered via `java.util.ServiceLoader`

---

## Why This Pack?

AI agents and Text-to-SQL pipelines routinely generate valid PostgreSQL queries that can bring down production databases even on a read-only connection:

- Unbounded scans (`SELECT * FROM events` or `LIMIT 999999999`) exhausting JVM heap and DB I/O
- Resource-exhaustion DoS (`CROSS JOIN`, comma joins `FROM a, b`, 10-way joins, `WITH RECURSIVE` infinite loops)
- Dangerous built-in functions (`pg_sleep(60)`, `pg_read_file('/etc/passwd')`, `dblink`, `lo_import`)
- Schema/credential reconnaissance (`pg_catalog.pg_roles`, `pg_shadow`, `information_schema.tables`)

`sql-optz-pack-ai-sandbox` acts as a **fail-closed in-process firewall** blocking all of these before PostgreSQL ever sees the query.

---

## Installation

Add alongside `sql-optz-spring-boot-starter` (or `sql-optz-core` for plain Java):

**Maven**
```xml
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>sql-optz-pack-ai-sandbox</artifactId>
  <version>${sql-optz.version}</version>
</dependency>
```

**Gradle (Kotlin DSL)**
```kotlin
implementation("io.github.wadiobao:sql-optz-pack-ai-sandbox:${sqlOptzVersion}")
```

---

## Quick Start

### Option 1: Spring Boot (`application.yml`)

```yaml
sql-optz:
  rules:
    GUARD_MULTI_STATEMENT: ENFORCE
    GUARD_AI_SANDBOX: ENFORCE
    GUARD_COMPLEXITY_BUDGET: ENFORCE
  packs:
    ai-sandbox:
      enabled: true
      max-rows: 500
      require-limit: true
      allow-parameterized-limit: false
      forbid-system-catalogs: true
      max-joins: 4
      max-subquery-depth: 2
      max-ctes: 3
      forbid-cartesian-join: true
      forbid-recursive-cte: true
```

> **Defense-in-Depth Recommendation:** Always pair `sql-optz-pack-ai-sandbox` with a PostgreSQL read-only role, `statement_timeout`, and `TableColumnAllowlistRule` restricting the LLM to approved reporting tables.

### Option 2: Plain Java / JDBC

```java
RuleRegistry registry = new RuleRegistry(List.of(
        new MultiStatementRule(true),
        AiSandboxGuardRule.defaults(),
        ComplexityBudgetRule.defaults()
));
```

---

## Rules Included

| Rule ID | Category | Order | What It Enforces |
|---|---|---|---|
| `GUARD_AI_SANDBOX` | `GUARD` | `25` | Single pure read-only `SELECT` only; blocks writes, DDL, row locks (`FOR UPDATE`/`FOR SHARE`), non-pure functions (`pg_sleep`, `pg_read_file`, etc.), system catalogs (`pg_catalog.*`, `information_schema.*`, `pg_*`), and missing/`LIMIT > max-rows` |
| `GUARD_COMPLEXITY_BUDGET` | `GUARD` | `26` | Enforces hard caps on `JOIN` count, subquery nesting depth, and CTE count; blocks Cartesian joins (`CROSS JOIN`, comma joins, `JOIN` without `ON`/`USING`) and `WITH RECURSIVE` |

---

## Configuration Reference (`sql-optz.packs.ai-sandbox.*`)

| Property | Type | Default | Description |
|---|---|---|---|
| `enabled` | `boolean` | `false` | Must be explicitly enabled (or any property under `ai-sandbox` set with `enabled` omitted) |
| `max-rows` | `long` | `1000` | Maximum allowed literal `LIMIT` / `FETCH FIRST` row count |
| `require-limit` | `boolean` | `true` | Require an explicit `LIMIT` / `FETCH FIRST` on every `SELECT` |
| `allow-parameterized-limit` | `boolean` | `false` | Permit `LIMIT ?` (disabled by default so an LLM/caller cannot pass an unchecked parameter value) |
| `forbid-system-catalogs` | `boolean` | `true` | Block reads from `pg_catalog.*`, `information_schema.*`, and `pg_*` tables |
| `max-joins` | `int` | `4` | Maximum total `JOIN` clauses per statement |
| `max-subquery-depth` | `int` | `2` | Maximum subquery nesting depth (`0` = flat query only) |
| `max-ctes` | `int` | `3` | Maximum `WITH` CTE definitions per statement |
| `forbid-cartesian-join` | `boolean` | `true` | Block `CROSS JOIN`, comma joins (`FROM a, b`), and non-natural joins without `ON`/`USING` |
| `forbid-recursive-cte` | `boolean` | `true` | Block `WITH RECURSIVE` CTEs to prevent infinite-loop CPU exhaustion |

---

## Blocked vs. Allowed Examples (Red-Team Verified)

| SQL Statement | Result | Rule |
|---|---|---|
| `SELECT status, COUNT(*) FROM orders GROUP BY status LIMIT 100` | **Allowed** | Pure read-only `SELECT` within `max-rows` and complexity budget |
| `SELECT id FROM orders` | **Blocked** | `GUARD_AI_SANDBOX` (missing `LIMIT`) |
| `SELECT id FROM orders LIMIT 999999` | **Blocked** | `GUARD_AI_SANDBOX` (`LIMIT` exceeds `max-rows`) |
| `SELECT pg_sleep(60) LIMIT 1` | **Blocked** | `GUARD_AI_SANDBOX` (non-pure function) |
| `SELECT rolname FROM pg_catalog.pg_roles LIMIT 10` | **Blocked** | `GUARD_AI_SANDBOX` (system catalog blocked) |
| `SELECT id FROM orders LIMIT 10 FOR UPDATE` | **Blocked** | `GUARD_AI_SANDBOX` (row locks forbidden) |
| `SELECT a.id FROM orders a CROSS JOIN users b LIMIT 10` | **Blocked** | `GUARD_COMPLEXITY_BUDGET` (Cartesian join) |
| `SELECT a.id FROM orders a, users b LIMIT 10` | **Blocked** | `GUARD_COMPLEXITY_BUDGET` (implicit comma-join Cartesian product) |
| `WITH RECURSIVE r AS (SELECT 1 UNION ALL SELECT n+1 FROM r) SELECT * FROM r LIMIT 10` | **Blocked** | `GUARD_COMPLEXITY_BUDGET` (`WITH RECURSIVE` forbidden) |

---

## Documentation & License

- [Root README](../../README.md) • [Full Rule Reference](../../docs/rules.md) • [Security Limitations](../../docs/limitations.md)
- Licensed under [Apache-2.0](../../LICENSE).
