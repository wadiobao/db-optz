# `db-optz-pack-optimizer` — Polyglot Query Optimizer Suite Pack

Optional **Axis-2 Polyglot Domain Pack** delivering **23 deep query optimization advisory rules**
(**17 SQL / PostgreSQL 15–17 + Hibernate/JPA** rules and **6 MongoDB 5–8** aggregation/projection
rules) with **zero false positives** against modern PostgreSQL and MongoDB planner optimizations.

- **Two-Axis Plugin Isolation:** Declares `<optional>true</optional>` on both `db-optz-sql-core`
  and `db-optz-mongo` — adding `db-optz-pack-optimizer` to a Mongo-only service pulls **zero SQL /
  JSqlParser** classes, and adding it to a PostgreSQL-only service pulls **zero MongoDB** classes.
- **Zero-Allocation Hot-Path:** Every rule reads the single-pass IR bitflags (`StatementInfo`,
  `QueryScopeInfo`, `MongoOperationInfo`) and cached `SchemaMetadata` — zero re-parsing, zero
  synchronous DB round-trips, and zero raw SQL/BSON literals in findings.
- **Opt-In Activation:** Auto-discovered via `java.util.ServiceLoader` (`RulePack` + `MongoRulePack`)
  and activated explicitly via `db-optz.packs.optimizer.enabled=true`.

---

## Installation

```xml
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-pack-optimizer</artifactId>
  <version>0.5.0-SNAPSHOT</version>
</dependency>
```

```yaml
db-optz:
  packs:
    optimizer:
      enabled: true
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

---

## Usage Examples

### Plain Java — SQL (`OptimizerRulePack`)

```java
OptimizerRulePack pack = new OptimizerRulePack();
List<SqlRule> optimizerRules = pack.createRules(new RulePackConfig(Map.of(
        "enabled", true,
        "toast-avg-width-bytes", 512,
        "hibernate-pagination-min-rows", 5_000L)));

RuleEngine engine = new RuleEngine(
        CachingSqlParser.create(ParserConfig.defaults()),
        new RuleRegistry(optimizerRules),
        new ModeResolver(Mode.SUGGEST, Map.of()),
        Clock.systemUTC(),
        false,
        schemaMetadata);

Outcome out = engine.evaluate(
        "SELECT o.id, o.status, i.sku FROM orders o "
                + "LEFT JOIN order_items i ON i.order_id = o.id ORDER BY o.created_at DESC");
// Emits LINT_HIBERNATE_IN_MEMORY_PAGINATION when orders >= 5,000 rows and no LIMIT is present
```

### Plain Java — MongoDB (`OptimizerMongoRulePack`)

```java
MongoConfig cfg = MongoConfig.defaults();
MongoRuleRegistry registry = MongoRuleRegistry.fromConfig(
        cfg,
        false,
        List.of(new OptimizerMongoRulePack()),
        Map.of(OptimizerMongoRulePack.PACK_ID, new RulePackConfig(Map.of("enabled", true))),
        List.of());

MongoRuleEngine engine = new MongoRuleEngine(
        cfg, registry,
        new ModeResolver(Mode.SUGGEST, Map.of()),
        new RuntimeControl(true, false),
        publisher,
        EvaluationMetrics.NOOP,
        null, null);
```

### Spring Boot — Selective Rule Override

```yaml
db-optz:
  packs:
    optimizer:
      enabled: true
  rules:
    OPT_UNION_VS_UNION_ALL: OFF         # Mute INFO-level UNION advisory
    MONGO_OPT_MISSING_PROJECTION: OFF   # Mute when using full-entity MongoTemplate reads
    OPT_MULTI_ONE_TO_MANY_FANOUT_JOIN: SUGGEST
```

---

## SQL / PostgreSQL 15–17 & Hibernate Rules (17 Rules, `RuleCategory.LINT`)

| Rule ID | Severity | What It Detects & Key False-Positive Guardrails |
|---|---|---|
| `OPT_MIXED_DIRECTION_ORDER_BY` | `WARN` | Multi-column `ORDER BY` mixing `ASC`/`DESC` or non-default `NULLS FIRST/LAST` without a direction-matched B-tree index (`pg_index.indoption`, skipping expression-first indexes). Never flags single-column `DESC`, equality-fixed leading columns, or explicit PG defaults (`ASC NULLS LAST` / `DESC NULLS FIRST`). |
| `OPT_ILIKE_WITHOUT_TRIGRAM` | `WARN` | `ILIKE` / `~*` (including prefix `ILIKE 'abc%'`) on tables `>= 10k` rows lacking a per-column `gin_trgm_ops`/`gist_trgm_ops` index or indexed `citext` (note: PG cannot use a `(lower(col))` expression index for `ILIKE` without rewriting to `lower(col) LIKE ...`). |
| `OPT_PARTIAL_INDEX_CANDIDATE` | `INFO` | Constant literal equality matching `< 5%` of `>= 50k` rows via SHA-256 hashed `pg_stats` MCVs (zero raw literals; canonicalizes PG `boolean` `{t,f}` and `numeric` trailing zeros), skipping PK/UNIQUE columns and tables that already have partial indexes. |
| `OPT_CROSS_TABLE_OR_JOIN` | `WARN` | `OR` inside `JOIN ON`, a single `WHERE` `OR` expression spanning `>= 2` tables, or single-table `OR` missing a B-tree leading index on `>= 10k` rows (never flags two separate single-table `OR`s joined by `AND`, or single-table `OR` when all columns are B-tree indexed for PG `BitmapOr`). |
| `OPT_MULTI_ONE_TO_MANY_FANOUT_JOIN` | `WARN` | `>= 2` non-unique 1:N child tables joined onto the same parent (Hibernate multi-`JOIN FETCH` $N \times M$ fan-out). Skips 1:1 UNIQUE FK children. |
| `OPT_NON_STRICT_OUTER_JOIN_PREDICATE` | `WARN` | Non-strict `COALESCE`/`IS NOT DISTINCT FROM`/`CASE` on `LEFT JOIN` right-side columns in `WHERE` (blocks PG `reduce_outer_joins`). Ignores strict `=` predicates. |
| `OPT_REDUNDANT_COUNT_JOIN` | `WARN` | `COUNT(DISTINCT ...)` with unfiltered `LEFT JOIN` (Spring Data `Page<T>` count query that PG `analyzejoins.c` cannot prune; exempts anti-joins `WHERE r.id IS NULL`, `LIKE`, and bridge joins). |
| `OPT_UNUSED_LEFT_JOIN` | `INFO` | `LEFT JOIN` target unreferenced across `SELECT`, `WHERE` (including anti-joins `IS NULL`), `GROUP BY`, `HAVING` (including aggregates), `ORDER BY`, or downstream bridge joins (skips `SELECT *`). |
| `OPT_CORRELATED_SELECT_SUBQUERY` | `WARN` | Correlated scalar subquery in `SELECT` (SQL-level N+1 `SubPlan`; PG 15–17 does not auto-decorrelate). Exempts small top-K queries (`LIMIT <= 20`). |
| `OPT_NOT_IN_NULLABLE_SUBQUERY` | `WARN` | `NOT IN (SELECT ...)` where either side may be `NULL` (3VL empty-result trap + blocks `Hash Anti Join`). Skips when both sides are proven `NOT NULL` (or guarded with `IS NOT NULL`) with no outer join or inner `JOIN`. |
| `OPT_CTE_OPTIMIZATION_FENCE` | `WARN` | `WITH ... AS MATERIALIZED` or multi-ref (`>= 2`) non-recursive CTEs that block outer `WHERE` pushdown. Never flags single-ref CTEs (auto-inlined in PG 12–17). |
| `OPT_COUNT_FOR_EXISTENCE` | `WARN` | Scalar `(SELECT COUNT(*) FROM ...) > 0` / `0 < (SELECT COUNT(*) ...)` / `= 0` existence checks instead of short-circuiting `[NOT] EXISTS (SELECT 1 ...)` (never flags plain `HAVING COUNT(*) > 0` group filters). |
| `OPT_HAVING_NON_AGGREGATE` | `WARN` | Non-aggregate filter in `HAVING` on actual `GROUP BY` columns (skips no-`GROUP BY`, `ROLLUP`/`CUBE`/`GROUPING SETS`, and `SELECT` aggregate aliases). |
| `OPT_UNION_VS_UNION_ALL` | `INFO` | Deduplicating `UNION` without `ALL` forcing full `Unique`/`HashAggregate`. |
| `OPT_TOAST_COLUMN_IN_LIST_QUERY` | `WARN` | Multi-row `SELECT` projecting wide/TOASTed columns (`text`/`jsonb`/`bytea`/arrays with `pg_stats.avg_width > 512B`). Skips PK/UNIQUE point lookups and `LIMIT <= 20`. |
| `OPT_REDUNDANT_DISTINCT` | `INFO` | `SELECT DISTINCT` on a single base table whose bare top-level projected columns cover `PK` or `NOT NULL` / PG 15+ `UNIQUE NULLS NOT DISTINCT`. Skips `DISTINCT ON`, SRFs, `GROUP BY`, aggregates, wrapped expressions like `(id % 2)`, and nullable `UNIQUE`. |
| `LINT_HIBERNATE_IN_MEMORY_PAGINATION` | `WARN` | Hibernate `HHH90003004` signature: unbounded `ORDER BY SELECT` with 1:N `LEFT JOIN` projecting both parent & child without SQL `LIMIT` on tables `>= 5k` rows (exempts single-parent PK/UNIQUE lookups `WHERE parent.id = ?`). |

---

## MongoDB 5–8 Optimization Rules (6 Rules, `RuleCategory.LINT`)

| Rule ID | Severity | What It Detects & Key False-Positive Guardrails |
|---|---|---|
| `MONGO_OPT_UNINDEXED_LOOKUP` | `WARN` | `$lookup` joining on `foreignField != "_id"` (reminds to verify/create index on foreign collection; skips `_id`). |
| `MONGO_OPT_STAGE_ORDER` | `WARN` | `$match` targeting root fields placed after `$lookup` or `$unwind`. Never flags `$sort -> $match` (auto-hoisted in MongoDB 5–8), `$group -> $match` (`HAVING`), or `$unwind -> $match` filtering the unwound path. |
| `MONGO_OPT_PIPELINE_LOOKUP_NO_MATCH` | `WARN` | Pipeline-only `$lookup` (`let + pipeline`, no `foreignField`) missing a leading `$match` at stage 0. Never flags MongoDB 5+ concise `localField + foreignField + pipeline`. |
| `MONGO_OPT_FACET_NO_PRIOR_MATCH` | `WARN` | `$facet` with no preceding `$match` / `$geoNear` / `$search` (sub-pipelines inside `$facet` cannot use indexes). |
| `MONGO_OPT_MISSING_PROJECTION` | `INFO` | Multi-document `find()` omitting `.projection(...)` (`limit == null || limit > 1`). Skips single-doc `limit == 1`. |
| `MONGO_OPT_LATE_PROJECT` | `INFO` | `$project` applied only after `$lookup` (with no earlier `$project` before `$lookup`, and not solely reshaping the joined `as` field), carrying full outer documents through join buffers. |

---

## Related Guides

- [Query Optimization Suite Guide](../../docs/query-optimization.md) — Architecture, ESR & Covering DDL guardrails, `SafeSqlRewriter`, and zero-false-positive matrix.
- [Rule Reference](../../docs/rules.md) — Full catalog of `GUARD`, `LINT`, `EXPLAIN`, and `MONGO_*` rules.
