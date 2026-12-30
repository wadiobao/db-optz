# `db-optz-pack-ai-sandbox`

**Polyglot fail-closed execution sandbox for LLM-generated (Text-to-SQL & Text-to-MQL) and untrusted BI queries on PostgreSQL & MongoDB.**

> Part of [`db-optz`](../../README.md) • Polyglot Domain Pack (`<optional>true</optional>` on both `db-optz-sql-core` & `db-optz-mongo` — never pulls an unused DB engine!) • Auto-discovered via `java.util.ServiceLoader` (`RulePack` + `MongoRulePack`)

---

## Why This Pack?

AI agents and Text-to-SQL pipelines routinely generate valid PostgreSQL queries that can bring down production databases even on a read-only connection:

- Unbounded scans (`SELECT * FROM events`, `LIMIT 999999999`, `LIMIT ALL`, `FETCH FIRST 10 ROWS WITH TIES`, or subquery-only `LIMIT 1` masking an unbounded outer query) exhausting JVM heap and DB I/O
- Resource-exhaustion DoS (`CROSS JOIN`, comma joins `FROM a, b`, degenerate `JOIN ... ON 1 = 1`, 10-way joins, `WITH RECURSIVE` infinite loops, and memory/row-amplifying functions like `generate_series`, `repeat`, `lpad`, `rpad`, `unnest`)
- Dangerous built-in functions (`pg_sleep(60)`, `pg_read_file('/etc/passwd')`, `dblink`, `lo_import`)
- Schema/credential reconnaissance (`pg_catalog.pg_roles`, `pg_shadow`, `information_schema.tables`, 3-part `<db>.information_schema.*`, `pg_temp.*`, `pg_toast.*`)

`db-optz-pack-ai-sandbox` acts as a **fail-closed in-process firewall** blocking all of these before PostgreSQL ever sees the query.

---

## Installation

Add alongside `db-optz-spring-boot-starter` (or `db-optz-sql-core` for plain Java):

**Maven**
```xml
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-pack-ai-sandbox</artifactId>
  <version>${db-optz.version}</version>
</dependency>
```

**Gradle (Kotlin DSL)**
```kotlin
implementation("io.github.wadiobao:db-optz-pack-ai-sandbox:${sqlOptzVersion}")
```

---

## Quick Start

### Option 1: Spring Boot (`application.yml`)

```yaml
db-optz:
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

> **Defense-in-Depth Recommendation:** Always pair `db-optz-pack-ai-sandbox` with a PostgreSQL read-only role, `statement_timeout`, and `TableColumnAllowlistRule` restricting the LLM to approved reporting tables.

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

| Rule ID | Engine | Category | Order | What It Enforces |
|---|---|---|---|---|
| `GUARD_AI_SANDBOX` | SQL | `GUARD` | `25` | Single pure read-only `SELECT` only; blocks writes, DDL, row locks (`FOR UPDATE`/`FOR SHARE`), non-pure functions (`pg_sleep`, `pg_read_file`, etc.), DoS amplifying functions (`generate_series`, `unnest`, `repeat`, `lpad`, `rpad`), 1/2/3-part system catalogs (`pg_catalog.*`, `information_schema.*`, `pg_temp.*`, `pg_toast.*`, `pg_*`), and missing/unbounded/subquery-only outer `LIMIT` (`LIMIT ALL`, `LIMIT NULL`, `FETCH ... WITH TIES`, `FETCH ... PERCENT`, or `> max-rows`) |
| `GUARD_COMPLEXITY_BUDGET` | SQL | `GUARD` | `26` | Enforces hard caps on `JOIN` count, subquery nesting depth, and CTE count; blocks Cartesian joins (`CROSS JOIN`, comma joins, `JOIN` without `ON`/`USING`, and degenerate `JOIN ON 1 = 1` / `ON true`) and `WITH RECURSIVE` |
| `MONGO_GUARD_AI_SANDBOX` | MongoDB | `GUARD` | `35` | Strict Text-to-MQL sandbox: collection allowlist/denylist, blocks `$out`/`$merge`/`$documents`/admin stages/metadata reconnaissance (`listCollections`, `serverStatus`)/`explain()`, enforces 64-bit `limit <= maxRows` (invalidated by `$unwind`/`$lookup`), `skip <= maxSkip`, nested `$facet` stage & `$lookup` budgets, and enforces inclusion projection blocking `deniedFields` across projections, aliases, filters, and `distinct()` |

---

## Configuration Reference (`db-optz.packs.ai-sandbox.*`)

| Property | Type | Default | Description |
|---|---|---|---|
| `enabled` | `boolean` | `false` *(auto `true` if any property under `ai-sandbox` is configured)* | Enables the AI Sandbox pack (boolean values are strictly validated — typos fail fast at startup) |
| `max-rows` | `long` | `1000` | Maximum allowed **outer** static literal `LIMIT` / `FETCH FIRST` row count |
| `max-offset` | `long` | `10000` | Maximum allowed `OFFSET` (literal or bound parameter); blocks dynamic, cast, named-parameter, and subquery `OFFSET` expressions |
| `require-limit` | `boolean` | `true` | Require an explicit **outer** `LIMIT` / `FETCH FIRST` on every `SELECT` (subquery limits do not satisfy outer cap; `LIMIT ALL`/`NULL`/`WITH TIES`/`PERCENT` rejected) |
| `allow-parameterized-limit` | `boolean` | `false` | Permit `LIMIT ?` / unchecked `OFFSET ?` (disabled by default so an LLM/caller cannot pass an unchecked parameter value) |
| `forbid-system-catalogs` | `boolean` | `true` | Block 1/2/3-part reads from `pg_catalog.*`, `information_schema.*`, `pg_temp.*`, `pg_toast.*`, and `pg_*` tables |
| `forbid-amplifying-functions` | `boolean` | `true` | Block set-returning, ReDoS, and memory-amplifying functions (`generate_series`, `unnest`, `repeat`, `lpad`, `rpad`, `regexp_matches`, `jsonb_array_elements`, + `SqlDialect.amplifyingFunctions()`) |
| `forbid-pii-columns` | `boolean` | `true` | Block explicit reads and `SELECT *` / `TABLE` (failing closed when schema metadata is unavailable) on tables carrying `@dboptz:pii` columns even without `db-optz-pack-fintech` |
| `allowed-tables` | `List<String>` | `[]` | Optional strict schema-aware table/view allowlist (exact match required; when non-empty, only listed tables may be queried) |
| `denied-tables` | `List<String>` | `[]` | Tables always forbidden (takes precedence over `allowed-tables` — fail-closed, including 3-part `catalog.schema.table` names) |
| `denied-columns` | `List<String>` | `[password_hash, *_secret, *_token]` | Column names or `*` wildcard globs forbidden in projections and `SELECT *` / `TABLE` (failing closed when schema metadata is unavailable) |
| `max-joins` | `int` | `4` | Maximum total `JOIN` clauses per statement |
| `max-subquery-depth` | `int` | `2` | Maximum subquery nesting depth (`0` = flat query only) |
| `max-ctes` | `int` | `3` | Maximum `WITH` CTE definitions per statement |
| `max-set-operations` | `int` | `2` | Maximum chained `UNION` / `UNION ALL` / `INTERSECT` / `EXCEPT` operations |
| `forbid-cartesian-join` | `boolean` | `true` | Block `CROSS JOIN`, comma joins (`FROM a, b`), non-natural joins without `ON`/`USING`, and degenerate `JOIN ON 1 = 1` / `ON true` |
| `forbid-recursive-cte` | `boolean` | `true` | Block `WITH RECURSIVE` CTEs to prevent infinite-loop CPU exhaustion |

---

## Blocked vs. Allowed Examples (Red-Team Verified)

| SQL Statement | Result | Rule |
|---|---|---|
| `SELECT status, COUNT(*) FROM orders GROUP BY status LIMIT 100` | **Allowed** | Pure read-only `SELECT` within `max-rows` and complexity budget |
| `SELECT id FROM orders UNION ALL SELECT id FROM archived_orders LIMIT 100` | **Allowed** | Bounded outer set operation within `max-rows` |
| `SELECT id FROM orders` | **Blocked** | `GUARD_AI_SANDBOX` (missing outer `LIMIT`) |
| `SELECT id FROM orders WHERE id IN (SELECT id FROM t LIMIT 1)` | **Blocked** | `GUARD_AI_SANDBOX` (subquery `LIMIT 1` cannot satisfy missing outer `LIMIT`) |
| `SELECT id FROM orders LIMIT 999999` *(or `LIMIT ALL` / `FETCH FIRST 10 ROWS WITH TIES`)* | **Blocked** | `GUARD_AI_SANDBOX` (exceeds `max-rows` or unbounded/tie-expanded cap) |
| `SELECT pg_sleep(60) LIMIT 1` | **Blocked** | `GUARD_AI_SANDBOX` (non-pure function) |
| `SELECT repeat('X', 50000000) LIMIT 1` *(or `generate_series(1, 10000000)`)* | **Blocked** | `GUARD_AI_SANDBOX` (DoS memory/row-amplifying function) |
| `SELECT rolname FROM pg_catalog.pg_roles LIMIT 10` *(or `mydb.information_schema.tables`)* | **Blocked** | `GUARD_AI_SANDBOX` (system catalog blocked across 1/2/3-part names) |
| `SELECT id FROM orders LIMIT 10 FOR UPDATE` | **Blocked** | `GUARD_AI_SANDBOX` (row locks forbidden) |
| `SELECT a.id FROM orders a CROSS JOIN users b LIMIT 10` *(or `JOIN users b ON 1 = 1`)* | **Blocked** | `GUARD_COMPLEXITY_BUDGET` (Cartesian / tautology join) |
| `SELECT a.id FROM orders a, users b LIMIT 10` | **Blocked** | `GUARD_COMPLEXITY_BUDGET` (implicit comma-join Cartesian product) |
| `WITH RECURSIVE r AS (SELECT 1 UNION ALL SELECT n+1 FROM r) SELECT * FROM r LIMIT 10` | **Blocked** | `GUARD_COMPLEXITY_BUDGET` (`WITH RECURSIVE` forbidden) |

---

## Documentation & License

- [Root README](../../README.md) • [Full Rule Reference](../../docs/rules.md) • [Security Limitations](../../docs/limitations.md)
- Licensed under [Apache-2.0](../../LICENSE).
