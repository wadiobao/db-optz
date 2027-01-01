# Query Optimization Suite Guide

`db-optz` combines **three zero-hop runtime truth sources** to deliver accurate, low-overhead query optimization advice and mathematically-proven SQL rewrites for **PostgreSQL 15–17**, **Hibernate / Spring Data JPA**, and **MongoDB 5–8**:

1. **Single-Pass IR (`StatementInfo`, `QueryScopeInfo`, `MongoOperationInfo`)** — extracted once per distinct query shape on cache miss into literal-free bitflags and compact records (no re-parsing on the hot path).
2. **Background SWR Catalog & Stats Metadata (`PostgresMetadataDialect`)** — loads `INCLUDE` covering columns (`k.pos > indnkeyatts`), `indoption` sort directions, `pg_opclass.opcname`, PG 15+ `indnullsnotdistinct`, declarative partitioning (`relkind = 'p'`), `pg_stats.avg_width`, SHA-256-hashed MCV frequencies (for tables `>= 10,000` rows), and `SHOW work_mem`.
3. **Planner-Only Async `EXPLAIN`** — runs `EXPLAIN (FORMAT JSON)` (and `GENERIC_PLAN` on PG 16+) on PostgreSQL, or 5-gate `QUERY_PLANNER` across Classic, SBE (6–8), Sharded, and Aggregate plans on MongoDB. Never executes `EXPLAIN ANALYZE` or `EXECUTION_STATS`.

```mermaid
flowchart LR
    Q["SQL / MQL Query"] --> IR["Single-Pass IR\n(bitflags · zero literals)"]
    Meta["Background SWR Metadata\n(pg_index · pg_stats · work_mem)"] --> Core["Core Rules & Tracking\n(sql-core · jdbc-proxy · mongo)"]
    Meta --> Pack["db-optz-pack-optimizer\n(17 SQL + 6 MongoDB rules)"]
    IR --> Core
    IR --> Pack
    IR --> Rewriter["SafeSqlRewriter\n(11 provably-safe rewrites)"]
    Explain["Planner-Only Async EXPLAIN"] --> DDL["ESR + Covering DDL Advisor\n(PG CONCURRENTLY / Mongo createIndex)"]
    IR --> DDL
    Meta --> DDL
```

---

## 1. Quick Configuration (`application.yml`)

Core upgrades (non-sargable arithmetic/cast lints, JOIN key type-family checks, `IN`-list plan-cache thrashing tracker, ESR/covering DDL synthesis, `work_mem` disk-spill alerts, and MongoDB ESR / `_id: 0` covered-query explain) work automatically with the database plugin alone.

Add `db-optz-pack-optimizer` only if you want the 23 opt-in advisory rules (`db-optz.packs.optimizer.enabled=true`):

```xml
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-pack-optimizer</artifactId>
  <version>0.5.0-SNAPSHOT</version>
</dependency>
```

```yaml
db-optz:
  default-mode: SUGGEST
  explain:
    enabled: true                  # Required for ESR/covering DDL, disk-spill & Mongo _id:0 signals
    sample-rate: 0.1
    min-rows-threshold: 1000
  mongo:
    explain:
      enabled: true
      sample-rate: 0.1
      max-per-minute: 60
      max-concurrent: 2
  packs:
    optimizer:
      enabled: true                # Opt-in activation for the 23 deep advisory rules
      ilike-min-rows: 10000
      partial-index-min-rows: 50000
      partial-index-max-selectivity: 0.05
      single-table-or-min-rows: 10000
      correlated-subquery-exempt-limit: 20
      toast-avg-width-bytes: 512
      toast-min-rows: 1000
      toast-exempt-limit: 20
      hibernate-pagination-min-rows: 5000
```

> **Two-Axis Isolation:** `db-optz-pack-optimizer` marks both `db-optz-sql-core` and `db-optz-mongo` as `<optional>true</optional>`. Mongo-only services pull zero SQL/JSqlParser classes; PostgreSQL-only services pull zero MongoDB classes.

---

## 2. ESR & Covering Index DDL Advisor

### PostgreSQL (`IndexDdlAdvisor` in `db-optz-jdbc-proxy`)

When `EXPLAIN_SEQ_SCAN`, `EXPLAIN_HIGH_COST_SORT`, or `EXPLAIN_INEFFICIENT_INDEX_FILTER` triggers, `AsyncExplainAnalyzer` reuses the cached `StatementInfo` (zero re-parse, walking scopes from outermost to avoid picking inner CTEs/subqueries) and synthesizes a concrete `CREATE INDEX CONCURRENTLY ...` statement with strict PostgreSQL guardrails:

| Guardrail | Why It Matters | Behavior |
|---|---|---|
| **ESR key ordering** | Eliminates both heap filtering and blocking `Sort` | Single-value `=` first → multi-value `IN`/`= ANY(?)` → `ORDER BY` (with `ASC`/`DESC` & `NULLS`) → range (`>`, `>=`, `<`, `<=`, `BETWEEN`). |
| **Single-column `DESC` omission** | PG B-trees support free backward scans | Omits redundant `DESC` on single-column indexes; preserves mixed directions on multi-column indexes. |
| **2,704-byte / TOAST limit** | B-trees reject oversized tuples & cannot TOAST out-of-line | Rejects `text`, `jsonb`, `json`, `bytea`, `xml`, `tsvector`, `bit`/`varbit`, arrays, unbounded/wide `varchar`/`char`/`bpchar(>128)`, and `avg_width > 256` from `INCLUDE (...)`. |
| **HOT-update caveat** | Adding frequently updated columns to `INCLUDE` disables Heap-Only Tuples | Always appends a reminder to check write frequency before adding `INCLUDE` columns. |
| **63-byte `NAMEDATALEN` & quoting** | PG truncates at 63 **UTF-8 bytes** and rejects unquoted reserved words | Truncates on UTF-8 byte boundaries with an 8-hex SHA-256 suffix and double-quotes PG reserved keywords (`"order"`, `"user"`, `"group"`). |
| **Partitioned tables (`relkind = 'p'`)** | PG forbids `CREATE INDEX CONCURRENTLY` on partitioned parents | Emits `CREATE INDEX ... ON ONLY <parent>` + per-partition `CONCURRENTLY` + `ATTACH PARTITION`. |
| **Redundancy check** | Avoids recommending duplicate indexes | Matches existing non-expression-leading B-tree index columns, direction (`indoption`), and `NULLS FIRST/LAST`. |

### PostgreSQL `work_mem` Disk-Spill & Covering Opportunities

- **`EXPLAIN_DISK_SPILL_RISK` (`WARN`)** — Flags `Sort` and `Hash` nodes (excluding `Incremental Sort`, which buffers only prefix groups) where `Plan Rows × Plan Width > 80% of work_mem` (read via `SHOW work_mem` with transient-failure retry, defaulting to `4 MB`), emitting tailored sort vs. hash-join build-side advice. Guarded by `Double.isFinite(planRows)`.
- **`OPT_COVERING_INDEX_OPPORTUNITY` (`INFO`)** — Flags single-table `Index Scan` nodes (not `Index Only Scan`, and with **no residual heap `Filter`**) projecting `<= 4` columns where adding 1–2 small non-TOASTable missing columns to `INCLUDE (...)` unlocks an `Index Only Scan`.

### MongoDB 5–8 (`MongoAsyncExplainAnalyzer` in `db-optz-mongo`)

- **`MONGO_OPT_ESR_VIOLATION` (`WARN`)** — Detects blocking in-memory `SORT` over a B-tree `IXSCAN` (skipping non-B-tree `"hashed"`/`"2dsphere"`/`"text"` key patterns) and outputs `db.<coll>.createIndex(...)` following official MongoDB ESR rules:
  - Single-value `$in` (size `<= 1`) is classified as **Equality (`E`)**.
  - Multi-value `$in` (size `>= 2`) is classified as **Range (`R`)** and placed **after `Sort`** to prevent blocking `SORT` stages.
- **`MONGO_OPT_UNCOVERED_MISSING_ID_EXCLUSION` (`INFO`)** — Detects `FETCH` over `IXSCAN` when all projected top-level fields are already covered by a B-tree `keyPattern` and only forgetting `_id: 0` prevents `PROJECTION_COVERED`. Automatically suppressed for:
  - Already covered queries (`PROJECTION_COVERED`).
  - Explicit `_id: 1` or `_id: 0`.
  - Residual `FETCH.filter` predicates (adding `_id: 0` cannot eliminate `FETCH`).
  - Multikey indexes (`IXSCAN.isMultiKey: true`), non-B-tree indexes (`hashed`/`2dsphere`/`text`), computed projection expressions (`{ status: "$other" }`), and dotted embedded paths (`addr.city`).
- **Accurate explain context, anti-stampede dedupe & DoS bounds** — Forwards `let` variables and `Collation` documents to async `explain()`; uses atomic `putIfAbsent` dedupe with sort-aware keys (`|s:<field>:<dir>`) and rollback on rejection; shares a single pre-codec `maxBsonNodes` budget across all pipeline stages (including `Object[]` arrays); caps plan walking at `MAX_PLAN_NODES = 2,048`; gates async explain with `if (!op.parsed()) return;`.

---

## 3. Runtime ORM & Cache-Thrashing Detectors

| Rule ID | Module | Trigger | Actionable Fix |
|---|---|---|---|
| `LINT_PLAN_CACHE_IN_LIST_THRASHING` | `db-optz-jdbc-proxy` | Same arity-normalized SQL template (respecting `'...'`, `E'...'`, `$$...$$`, `"..."`, and comments) runs with `>= 10` distinct flat `IN (?, ...)` sizes — including overflow sizes `> 128` — inside an atomic rolling 60s window (bounded to `1,024` templates / `4,096` fingerprint cache entries). | Switch to PostgreSQL `= ANY(?)` array binding or enable `hibernate.query.in_clause_parameter_padding=true`. |
| `LINT_HIBERNATE_IN_MEMORY_PAGINATION` | `db-optz-pack-optimizer` | Unbounded `ORDER BY SELECT` with 1:N `LEFT JOIN` projecting both parent and child without SQL `LIMIT` on tables `>= 5,000` rows (Hibernate `HHH90003004`; exempts single-parent PK/UNIQUE lookups like `WHERE parent.id = ?`). | Paginate parent IDs first with SQL `LIMIT`/`Keyset`, then hydrate children with `WHERE parent_id = ANY(?)` or `@BatchSize`. |
| `OPT_MULTI_ONE_TO_MANY_FANOUT_JOIN` | `db-optz-pack-optimizer` | `>= 2` non-unique 1:N child tables joined onto the same parent (Hibernate multi-`JOIN FETCH` $N \times M$ explosion). | Split into separate queries (`@BatchSize` / `= ANY(?)`) or pre-aggregate in `LATERAL`. |
| `OPT_REDUNDANT_COUNT_JOIN` | `db-optz-pack-optimizer` | `COUNT(DISTINCT ...)` with unfiltered `LEFT JOIN` (Spring Data `Page<T>` count query). | Supply an explicit `@Query(countQuery = ...)` without the unused `LEFT JOIN`. |
| `OPT_TOAST_COLUMN_IN_LIST_QUERY` | `db-optz-pack-optimizer` | Multi-row `SELECT` projecting wide/TOASTed columns (`avg_width > 512B`) on tables `>= 1,000` rows. | Use Spring Data Interface Projection / DTO or Deferred Join (Late Row Lookup). |

---

## 4. `SafeSqlRewriter` (11 Provably-Safe Transforms)

`SafeSqlRewriter` is **opt-in** and preserves SQL 3-valued logic (`NULL`), bag cardinality, output column labels, integer/type widths, and JDBC `?` positional parameter order. Recursion depth is capped at `64` and any error returns the original SQL verbatim.

```java
SafeSqlRewriter rewriter = new SafeSqlRewriter();
RewriteResult result = rewriter.rewrite(sql, schemaMetadata, RewriteOptions.allSafe());
if (result.rewritten()) {
    String optimizedSql = result.sql();
    List<String> applied = result.appliedRewrites();
}
```

Use custom flags on `RewriteOptions` (backward-compatible 2-arg, 4-arg, and full 11-arg constructors) to enable transforms incrementally. See [rules.md](rules.md#provably-safe-sql-rewriter-safesqlrewriter-in-db-optz-sql-core) for exact preconditions on every transform.

---

## 5. Zero-False-Positive Matrix

`db-optz` intentionally suppresses warnings whenever the underlying database optimizer already handles the pattern or a rewrite would change semantics:

| Engine Pattern | Why It Is NOT Flagged / Rewritten |
|---|---|
| `ORDER BY col DESC` (single column) | PostgreSQL B-trees scan backward at identical cost. |
| `WHERE a = ? ORDER BY a ASC, b DESC` | Equality fixes `a`, leaving only 1 free sort column. |
| `WITH cte AS (SELECT ...) SELECT ... FROM cte` (1 ref) | PostgreSQL 12–17 automatically inlines non-recursive single-ref CTEs. |
| `JOIN ON a.int4_col = b.int8_col` / `varchar = text` | Cross-type `integer_ops` and binary-coercible text use indexes in PG. |
| `WHERE a = ? OR b = ?` (single table, both indexed) | PostgreSQL combines both indexes efficiently via `BitmapOr`. |
| `LEFT JOIN r ... WHERE r.col = ?` | PostgreSQL `reduce_outer_joins` already converts strict predicates. |
| `EXTRACT(YEAR FROM timestamptz_col) = 2026` | Refused: session `TimeZone` & DST invalidate fixed boundaries. |
| `DATE_TRUNC('day', date_col)` / `DATE_PART('year', date_col)` | Refused: PG lacks `(text, date)` overloads and promotes `date` to `timestamptz`. |
| `SELECT DISTINCT nullable_unique_col` | Refused unless PG 15+ `UNIQUE NULLS NOT DISTINCT` or `NOT NULL`. |
| `GROUP BY ROLLUP(...) HAVING ...` / `HAVING 100 / x > 1` / `HAVING x::int > 5` | Refused: `HAVING` filters synthesized subtotal rows, and pushing casts/division/modulo ahead of `WHERE` can raise runtime errors. |
| `COALESCE(real_col, 0.5)` / `COALESCE(int_col, 9999999999)` / `COALESCE(col, ?)` | Refused: avoids narrowing return type (`float8`/`bigint`), breaking `GROUP BY`/`DISTINCT`, or breaking JDBC `?` binding. |
| `LEFT JOIN r ... WHERE r.status <> ALL (SELECT ...)` | Refused: `NULL <> ALL (empty)` evaluates to `TRUE` under SQL 3VL (vacuous universal quantification). |
| `UNION` on `uuid`/`numeric` string literals or swapped PK column positions | Refused: distinct string literals can parse to identical PG values (`'10'` == `'10.0'`), and swapped projections can collide across branches. |
| `LEFT JOIN r ... WHERE r.id IS NULL` / `ORDER BY r.col` / `HAVING COUNT(r.id) > 0` | Exempt from `OPT_UNUSED_LEFT_JOIN` and `OPT_REDUNDANT_COUNT_JOIN`: right table is genuinely used as an anti-join, sort, or aggregate filter. |
| `(a.x = 1 OR a.x = 2) AND (b.y = 3 OR b.y = 4)` | Exempt from `OPT_CROSS_TABLE_OR_JOIN`: each `OR` expression targets a single table. |
| `SELECT DISTINCT (id % 2)` / `SELECT DISTINCT COUNT(id) ... GROUP BY` | Exempt from `OPT_REDUNDANT_DISTINCT`: non-injective expressions on a PK can produce duplicates. |
| MongoDB `$sort → $match` / `$group → $match` / `$unwind → $match` (on unwound field) | MongoDB 5–8 hoists `$sort → $match`; post-`$group` (`HAVING`) and unwound-field `$match` cannot be moved earlier without changing results. |
| MongoDB `$project → $lookup → $project` | Exempt from `MONGO_OPT_LATE_PROJECT`: early `$project` already pruned outer documents before `$lookup`. |
| MongoDB `$lookup` with `localField + foreignField + pipeline` | MongoDB 5+ automatically pushes down equality joins into the sub-pipeline. |
| MongoDB `$lookup` with `foreignField: "_id"` | `_id` is always uniquely indexed in every MongoDB collection. |
| MongoDB `IXSCAN.isMultiKey: true`, `"hashed"` key, computed or dotted projection | Cannot be guaranteed covered by adding `_id: 0` alone. |

---

## 6. Usage Examples (Before → Finding / DDL → After)

### A. PostgreSQL ESR + Covering `INCLUDE (...)` Index Advisor

Triggered automatically by async `EXPLAIN (FORMAT JSON)` when `db-optz.explain.enabled: true`
(or callable directly in tools/tests via `IndexDdlAdvisor.suggestEsrIndex`):

```sql
-- Query (E: tenant_id, status -> S: created_at -> R: amount, projecting id)
SELECT id, created_at
FROM orders
WHERE tenant_id = ? AND status = ? AND amount > ?
ORDER BY created_at DESC
LIMIT 20;
```

Generated suggestion (single-column `DESC` omitted because PG backward B-tree scans are free;
`id` added to `INCLUDE` for `Index Only Scan` with HOT-update reminder):

```sql
CREATE INDEX CONCURRENTLY idx_orders_tenant_id_status_created_at_amount_cov
    ON orders (tenant_id, status, created_at, amount) INCLUDE (id);
-- Note: avoid INCLUDE on frequently updated columns (disables PostgreSQL HOT updates).
```

Mixed-direction sort keeps explicit directions and `NULLS` ordering:

```sql
SELECT id FROM orders WHERE tenant_id = ? ORDER BY status ASC, created_at DESC NULLS LAST;
-- Suggestion key order: (tenant_id, status ASC, created_at DESC NULLS LAST)
```

Direct Java usage with cached `TableMetadata`:

```java
StatementInfo stmt = parser.parse(sql).statements().get(0);
Optional<String> ddl = IndexDdlAdvisor.suggestEsrIndex("orders", stmt, ordersMeta, "postgresql");
ddl.ifPresent(suggestion -> log.info("Recommended index: {}", suggestion));
```

> **TOAST & Partition Safety:** If the query selects a `jsonb` / `text` / `bytea` column, `INCLUDE (...)`
> is automatically omitted to respect PostgreSQL's ~2,704-byte B-tree tuple limit. For partitioned
> parents (`relkind = 'p'`), the advisor emits `CREATE INDEX ... ON ONLY <parent>` + per-partition
> `CONCURRENTLY` + `ATTACH PARTITION`.

---

### B. Hibernate / Spring Data JPA & Runtime Fixes

#### 1. Multi-Collection 1:N Fan-Out (`OPT_MULTI_ONE_TO_MANY_FANOUT_JOIN`) & In-Memory Pagination (`LINT_HIBERNATE_IN_MEMORY_PAGINATION`)

```sql
-- Before: 2x 1:N LEFT JOIN multiplies rows (N x M) and Hibernate strips LIMIT (HHH90003004 OOM)
SELECT o.id, o.status, i.sku, p.amount
FROM orders o
LEFT JOIN order_items i ON i.order_id = o.id
LEFT JOIN payments p    ON p.order_id = o.id
ORDER BY o.created_at DESC;

-- After: Step 1 paginate parent IDs with SQL LIMIT; Step 2 hydrate children via = ANY(?) / @BatchSize
SELECT o.id, o.status
FROM orders o
ORDER BY o.created_at DESC
LIMIT 20;

SELECT order_id, sku    FROM order_items WHERE order_id = ANY(?::bigint[]);
SELECT order_id, amount FROM payments    WHERE order_id = ANY(?::bigint[]);
```

#### 2. Spring Data `Page<T>` Count Query (`OPT_REDUNDANT_COUNT_JOIN`)

```java
// Before: auto-generated count query keeps unfiltered 1:N LEFT JOIN
@Query("SELECT DISTINCT o FROM Order o LEFT JOIN o.items i WHERE o.tenantId = :tenantId")
Page<Order> findByTenant(@Param("tenantId") Long tenantId, Pageable pageable);

// After: explicit countQuery removes the redundant join
@Query(
    value = "SELECT o FROM Order o LEFT JOIN FETCH o.items WHERE o.tenantId = :tenantId",
    countQuery = "SELECT COUNT(o.id) FROM Order o WHERE o.tenantId = :tenantId")
Page<Order> findByTenant(@Param("tenantId") Long tenantId, Pageable pageable);
```

#### 3. `IN`-List Plan-Cache Thrashing (`LINT_PLAN_CACHE_IN_LIST_THRASHING`)

```yaml
# Option 1 (Hibernate): pad IN-clause sizes to powers of 2 to stabilize QueryPlanCache & pg_stat_statements
spring:
  jpa:
    properties:
      hibernate.query.in_clause_parameter_padding: true
```

```sql
-- Option 2 (PostgreSQL native JDBC / jOOQ): bind a single array parameter
SELECT id, status FROM orders WHERE id = ANY(?::bigint[]);
```

#### 4. Wide/TOAST Column in List API (`OPT_TOAST_COLUMN_IN_LIST_QUERY`)

```java
// Before: loads full entity including 2 KB+ jsonb payload for 100 list rows
List<Order> findTop100ByTenantIdOrderByCreatedAtDesc(Long tenantId);

// After: Interface Projection / DTO selects only summary columns
interface OrderSummary {
    Long getId();
    String getStatus();
    Instant getCreatedAt();
}
List<OrderSummary> findTop100ByTenantIdOrderByCreatedAtDesc(Long tenantId);
```

#### 5. Correlated Scalar Subquery (`OPT_CORRELATED_SELECT_SUBQUERY`)

```sql
-- Before: PostgreSQL 15-17 runs a per-row SubPlan (SQL-level N+1)
SELECT o.id, (SELECT COUNT(*) FROM order_items i WHERE i.order_id = o.id) AS item_cnt
FROM orders o;

-- After: single-pass aggregation joined once
SELECT o.id, COALESCE(agg.item_cnt, 0) AS item_cnt
FROM orders o
LEFT JOIN (
    SELECT order_id, COUNT(*) AS item_cnt
    FROM order_items
    GROUP BY order_id
) agg ON agg.order_id = o.id;
```

---

### C. `SafeSqlRewriter` Practical Examples

```java
SafeSqlRewriter rewriter = new SafeSqlRewriter();

// Enable all 11 provably-safe transforms
RewriteResult all = rewriter.rewrite(sql, schemaMetadata, RewriteOptions.allSafe());

// Or enable selectively (e.g., only SCALAR_COUNT_TO_EXISTS + LEFT_JOIN_TO_INNER_JOIN)
RewriteOptions selective = new RewriteOptions(
        false, false, false, false, // original 4 flags
        true,  // rewriteScalarCountToExists
        false, // eliminateNotNullCoalesce
        false, // rewriteSargableDateFunc
        false, // eliminateRedundantDistinct
        false, // rewriteDisjointUnionToUnionAll
        false, // pushdownHavingToWhere
        true); // rewriteLeftJoinToInnerJoin
RewriteResult partial = rewriter.rewrite(sql, schemaMetadata, selective);
if (partial.rewritten()) {
    System.out.println("Applied: " + partial.appliedRewrites());
    System.out.println("SQL:     " + partial.sql());
} else {
    System.out.println("Skipped: " + partial.skippedReason());
}
```

| Transform | Input SQL | Rewritten SQL (or Refusal) |
|---|---|---|
| `SCALAR_COUNT_TO_EXISTS` | `SELECT u.id FROM users u WHERE (SELECT COUNT(*) FROM orders o WHERE o.user_id = u.id) > 0` | `SELECT u.id FROM users u WHERE EXISTS (SELECT 1 FROM orders o WHERE o.user_id = u.id)` |
| `COALESCE_NOT_NULL_ELIMINATION` | `SELECT u.id FROM users u WHERE COALESCE(u.email, 'none') = 'a@example.com'` | `SELECT u.id FROM users u WHERE u.email = 'a@example.com'` *(refused if `?` param or nullable)* |
| `SARGABLE_DATE_FUNC_REWRITE` | `SELECT id FROM users WHERE EXTRACT(YEAR FROM birth_date) = 2026` | `SELECT id FROM users WHERE (birth_date >= DATE '2026-01-01' AND birth_date < DATE '2027-01-01')` *(refused on `timestamptz`)* |
| `REDUNDANT_DISTINCT_ELIMINATION` | `SELECT DISTINCT id, email FROM users` | `SELECT id, email FROM users` *(refused on `DISTINCT ON` or nullable standard `UNIQUE`)* |
| `UNION_TO_UNION_ALL_DISJOINT` | `SELECT order_id FROM orders WHERE status = 'NEW' UNION SELECT order_id FROM orders WHERE status = 'PAID'` | `... UNION ALL ...` *(refused if branch lacks intra-branch uniqueness)* |
| `HAVING_PUSHDOWN_TO_WHERE` | `SELECT status, COUNT(*) FROM orders WHERE user_id = 1 GROUP BY status HAVING status = 'PAID' OR status = 'NEW'` | `SELECT status, COUNT(*) FROM orders WHERE user_id = 1 AND (status = 'PAID' OR status = 'NEW') GROUP BY status` |
| `LEFT_JOIN_TO_INNER_JOIN` | `SELECT u.id, o.order_id FROM users u LEFT JOIN orders o ON o.user_id = u.id WHERE o.status = 'PAID'` | `SELECT u.id, o.order_id FROM users u INNER JOIN orders o ON o.user_id = u.id WHERE o.status = 'PAID'` |

---

### D. MongoDB 5–8 Optimization Examples

#### 1. ESR Ordering with Multi-Value `$in` (`MONGO_OPT_ESR_VIOLATION`)

```javascript
// Query: tenantId (E) + status IN 2 values (R!) + sort createdAt (S)
db.orders.find({ tenantId: "t1", status: { $in: ["NEW", "PAID"] } })
  .sort({ createdAt: -1 })
  .limit(20);

// db-optz places multi-value $in AFTER Sort to eliminate blocking in-memory SORT:
db.orders.createIndex({ tenantId: 1, createdAt: -1, status: 1 });
```

#### 2. Unlocking Covered Scans (`MONGO_OPT_UNCOVERED_MISSING_ID_EXCLUSION`)

```javascript
// Before: even with index { tenantId: 1, status: 1, amount: 1 }, default _id forces FETCH!
db.orders.find({ tenantId: "t1" }, { status: 1, amount: 1 });

// After: excluding _id unlocks PROJECTION_COVERED (0 document fetches; ignored for multikey indexes)
db.orders.find({ tenantId: "t1" }, { status: 1, amount: 1, _id: 0 });
```

#### 3. Aggregation Pipeline Stage Order & `$lookup` (`db-optz-pack-optimizer`)

```javascript
// Before: triggers MONGO_OPT_STAGE_ORDER + MONGO_OPT_LATE_PROJECT + MONGO_OPT_FACET_NO_PRIOR_MATCH
db.orders.aggregate([
  { $lookup: { from: "items", localField: "_id", foreignField: "orderId", as: "items" } },
  { $match: { tenantId: "t1", status: "PAID" } },
  { $project: { status: 1, items: 1 } },
  { $facet: { counts: [{ $count: "total" }] } }
]);

// After: filter & narrow early + ensure index on items.orderId (MONGO_OPT_UNINDEXED_LOOKUP)
db.items.createIndex({ orderId: 1 });
db.orders.aggregate([
  { $match: { tenantId: "t1", status: "PAID" } },
  { $project: { _id: 1, status: 1 } },
  { $lookup: { from: "items", localField: "_id", foreignField: "orderId", as: "items" } },
  { $facet: { counts: [{ $count: "total" }] } }
]);
```

---

### E. Shift-Left CI Gate & Live Rule Tuning

Fail a JUnit 5 integration test when a regression re-introduces a specific optimization issue:

```java
@SpringBootTest(properties = {
    "db-optz.testing.record-findings=true",
    "db-optz.packs.optimizer.enabled=true"
})
class OrderQueryOptimizationIT {

    @Test
    @AssertDbOptzClean(failOnRules = {
        "OPT_MULTI_ONE_TO_MANY_FANOUT_JOIN",
        "LINT_HIBERNATE_IN_MEMORY_PAGINATION",
        "OPT_TOAST_COLUMN_IN_LIST_QUERY"
    })
    void orderListingUsesBoundedProjectionWithoutFanOut() {
        orderService.listSummaries(42L, PageRequest.of(0, 20));
    }
}
```

Silence a single noisy advisory rule at runtime without restarting (requires `db-optz.actuator.allow-write=true` behind Spring Security):

```bash
curl -X POST http://localhost:8080/actuator/dboptz \
  -H "Content-Type: application/json" \
  -d '{"ruleId": "OPT_UNION_VS_UNION_ALL", "mode": "OFF"}'
```

---

## 7. Verification

```bash
# Unit, boundary & anti-false-positive tests across all 15 modules (no Docker required)
./mvnw -B -ntp -Pbenchmark clean test

# Full suite including PostgreSQL Testcontainers DifferentialRewriteIT (Docker required)
./mvnw -B verify

# Verify plugin isolation (optional dependencies)
./mvnw -B -ntp -pl packs/optimizer dependency:tree -Dscope=compile
```
