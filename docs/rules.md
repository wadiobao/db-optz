# Built-in Rules

`db-optz` separates rules into two categories:

- **`GUARD`** — Security rules. In `ENFORCE` mode they block violating statements with `SqlGuardViolationException` (SQLState `SO001`). Unparseable statements or rule errors fail **closed** (`SO002` / `SO003`).
- **`LINT`** — Performance and style rules. Advisory only; they emit findings (`INFO` / `WARN`) and never block execution. Unparseable statements fail **open**.

All rules run in ascending `order()` within their category and never include SQL literal values in messages.

---

## Guard Rules

### `GUARD_MULTI_STATEMENT` (`order = 10`)

Blocks SQL texts containing more than one statement.

- **Default mode**: Uses JSqlParser's PostgreSQL lexer/parser to count statements (`SELECT 'a;b'` and `SELECT 1 /* ; */` are allowed).
- **Strict mode (`new MultiStatementRule(true)`)**: Also blocks any semicolon appearing before the final non-whitespace character, eliminating parser-vs-database disagreement risks.

| Mode | Behaviour |
|---|---|
| `OBSERVE` | Emits `ERROR` finding (no suggestion); statement runs |
| `SUGGEST` | Emits `ERROR` finding with suggestion; statement runs |
| `ENFORCE` | Throws `SqlGuardViolationException` (`SO001`) |

### `GUARD_READ_ONLY` (`order = 20`)

Allows only statements provably limited to reading data. Blocks:

- DML (`INSERT`, `UPDATE`, `DELETE`, `MERGE`, `SELECT ... INTO`, data-modifying CTEs such as `WITH d AS (DELETE ... RETURNING *) SELECT ...`)
- DDL (`CREATE`, `ALTER`, `DROP`, `TRUNCATE`, `GRANT`)
- Session & transaction control (`SET`, `RESET`, `BEGIN`, `COMMIT`, `ROLLBACK`, `LOCK`, `SELECT ... FOR UPDATE`)
- Opaque / unknown-effect statements (`CALL`, `EXECUTE`, `DO`, `EXPLAIN`, unsupported syntax)
- Any function not on the pure-function allow-list (blocks `pg_sleep`, `nextval`, `setval`, `pg_read_file`, `lo_import`, `dblink`, etc. by default)

Custom harmless functions can be added via `ParserConfig.defaults().withPureFunctions(...)`.

| Mode | Behaviour |
|---|---|
| `OBSERVE` / `SUGGEST` | Emits `ERROR` finding; statement runs |
| `ENFORCE` | Throws `SqlGuardViolationException` (`SO001`) |

> Not a substitute for a database role without write privileges. See [limitations.md](limitations.md).

### `GUARD_TABLE_COLUMN_ALLOWLIST` (`order = 30`)

Restricts statements to an explicit allow-list of tables and, optionally, per-table columns.

```java
TableColumnAllowlistRule rule = TableColumnAllowlistRule.builder()
        .allowTable("users", "id", "name")   // table + strict column allow-list
        .allowTable("orders")                 // table allowed, all columns permitted
        .build();
```

Key behaviours:
- Identifiers are matched case-insensitively after stripping surrounding double quotes per dot-separated segment (`"Public"."Users"` matches `public.users`).
- Schema-qualified names must match explicitly so `pg_catalog.users` cannot bypass an unqualified `users` entry.
- Table aliases (`SELECT u.password_hash FROM users u`) and nested subqueries/CTEs are resolved to their underlying table.
- When any referenced table has a column allow-list, wildcard projections (`SELECT *`, `SELECT u.*`) and ambiguous unqualified columns across multiple tables are blocked fail-closed.

| Mode | Behaviour |
|---|---|
| `OBSERVE` / `SUGGEST` | Emits `ERROR` finding; statement runs |
| `ENFORCE` | Throws `SqlGuardViolationException` (`SO001`) |

### `GUARD_WRITE_WITHOUT_WHERE` (`order = 100`)

Blocks `UPDATE` and `DELETE` statements that omit a `WHERE` clause or use a trivially always-true
predicate (`WHERE 1 = 1`, `WHERE true`, `WHERE id = 1 OR 1 = 1`), including writes nested inside
`WITH` CTEs.

| Mode | Behaviour |
|---|---|
| `OBSERVE` / `SUGGEST` | Emits `ERROR` finding; statement runs |
| `ENFORCE` | Throws `SqlGuardViolationException` (`SO001`) |

### `GUARD_LEDGER_APPEND_ONLY` (`order = 40`, module `db-optz-pack-fintech`)

Enforces append-only immutability on configured financial ledger tables (e.g. `ledger_entries`)
**or** any table carrying the PostgreSQL semantic tag `@dboptz:append-only` in `COMMENT ON TABLE`.
Allows `SELECT` and plain `INSERT` / `ON CONFLICT DO NOTHING`, while blocking `UPDATE`, `DELETE`,
`INSERT ... ON CONFLICT DO UPDATE`, `TRUNCATE`, `MERGE`, `DROP`, and `ALTER` targeting ledger
tables—including writes nested inside `WITH` CTEs.

| Mode | Behaviour |
|---|---|
| `OBSERVE` / `SUGGEST` | Emits `ERROR` finding; statement runs |
| `ENFORCE` | Throws `SqlGuardViolationException` (`SO001`) |

---

## Domain Rule Packs (`db-optz-pack-*`, *since 0.4.0*)

Domain packs live in standalone modules depending solely on `db-optz-sql-core`, self-register via
`java.util.ServiceLoader`, and configure uniformly under `db-optz.packs.<id>.*`.

### Multi-Tenant SaaS Pack (`db-optz-pack-saas`, `db-optz.packs.saas.*`)

#### `GUARD_TENANT_ISOLATION` (`order = 35`, `RuleCategory.GUARD`)
Enforces a top-level conjunctive (`AND`) equality predicate (`=` or non-negated `IN`) on
`tenant_id` (or a per-table column overridden via `@dboptz:tenant-scoped(org_id)`) in **every**
`SELECT`, `UPDATE`, and `DELETE` scope—including individual CTEs, subqueries, and multi-table joins.
- Rejects `OR` bypasses (`WHERE tenant_id = ? OR status = 'PUBLIC'`), self-comparison tautologies
  (`WHERE tenant_id = tenant_id`), unconstrained inner CTEs/subqueries, and `LEFT JOIN` right-side
  tables lacking isolation.
- Propagates `INNER JOIN` equivalences (`o.tenant_id = i.tenant_id AND o.tenant_id = ?`) and directed `LEFT JOIN` equivalences (`left → right` only, never `right → left`).
- **Runtime Anti-IDOR (`verify-tenant-context: true`)**: When `OptzTenantContext.open(tenantId)` is active on the request thread, verifies every SQL literal (via SHA-256 `BoundColumnValues`), JDBC `?` parameter (including `addBatch()`), and PostgreSQL `= ANY(?)` array element against the authenticated tenant without retaining or logging raw literals.
- Exempts tables listed in `exempt-tables` or tagged `@dboptz:global`.
- Supports `fail-closed-on-unknown-table: true` (pair with `db-optz.metadata.warmup-tagged-tables: true`).

#### `GUARD_TENANT_INSERT_REQUIRED` (`order = 36`, `RuleCategory.GUARD`)
Blocks `INSERT` statements targeting a tenant-scoped table unless they explicitly list target
columns (`INSERT INTO orders (tenant_id, ...) VALUES (?, ...)`) including the required tenant column.

### AI / Text-to-SQL Sandbox Pack (`db-optz-pack-ai-sandbox`, `db-optz.packs.ai-sandbox.*`)

#### `GUARD_AI_SANDBOX` (`order = 25`, `RuleCategory.GUARD`)
Fail-closed execution sandbox for LLM-generated or untrusted BI queries:
- Requires a single pure read-only `SELECT` (blocks writes, DDL, session/tx commands, row locks
  `FOR UPDATE`/`FOR SHARE`, and non-pure functions like `pg_sleep`, `pg_read_file`, `dblink`).
- Blocks queries against system catalogs (`pg_catalog.*`, `information_schema.*`, `pg_*`) when
  `forbid-system-catalogs: true`.
- Enforces an explicit literal `LIMIT <= max-rows` (default `1000`, configurable via `max-rows`).

#### `GUARD_COMPLEXITY_BUDGET` (`order = 26`, `RuleCategory.GUARD`)
Protects PostgreSQL from resource-exhausting queries by enforcing:
- `max-joins` (default `4`), `max-subquery-depth` (default `2`), `max-ctes` (default `3`)
- `forbid-cartesian-join` (default `true` — blocks `CROSS JOIN`, comma-joins `FROM a, b`, and joins without `ON`/`USING`)
- `forbid-recursive-cte` (default `true` — blocks `WITH RECURSIVE` infinite-loop DoS)

### PostgreSQL Semantic Tags (`COMMENT ON TABLE / COLUMN`)

| Tag | Target | Used By |
|---|---|---|
| `@dboptz:append-only` | Table | `GUARD_LEDGER_APPEND_ONLY` (`db-optz-pack-fintech`) |
| `@dboptz:pii` | Column | `GUARD_PII_COLUMN_ACCESS` / `LINT_PII_COLUMN_ACCESS` (`db-optz-pack-fintech`) |
| `@dboptz:tenant-scoped` / `@dboptz:tenant-scoped(<col>)` | Table | `GUARD_TENANT_ISOLATION`, `GUARD_TENANT_INSERT_REQUIRED` (`db-optz-pack-saas`) |
| `@dboptz:global` | Table | Exempts shared lookup tables from `GUARD_TENANT_ISOLATION` |

---

## Lint Rules

### `LINT_SELECT_STAR` (`order = 100`, `Severity.INFO`)

Flags `SELECT *` and `SELECT table.*` projections (including inside CTEs, subqueries, and `UNION` branches). Aggregate wildcards such as `COUNT(*)` are allowed.

### `LINT_LEADING_WILDCARD` (`order = 110`, `Severity.WARN`)

Flags `LIKE`, `ILIKE`, `NOT LIKE`, and `NOT ILIKE` expressions whose pattern starts with `%` (including `'%' || expr` and `concat('%', expr)`), which prevent PostgreSQL from using a standard B-tree index.

### `LINT_LARGE_OFFSET` (`order = 120`, `Severity.WARN`)

Flags literal or bound-parameter (`OFFSET ?`) clauses exceeding the configured threshold
(default: `1000`, configurable via `new LargeOffsetRule(maxOffset)`), generating a concrete
keyset (cursor-based) pagination template derived from the statement's `ORDER BY` clause and
primary key when available (for example `WHERE (created_at, id) < (?, ?) ORDER BY created_at DESC, id DESC LIMIT ?`).

### `LINT_FUNCTION_ON_INDEXED_COLUMN` (`order = 130`, `Severity.WARN`)

Flags functions wrapping a column in `WHERE` or `JOIN ON` predicates (for example
`WHERE LOWER(email) = ?` or `WHERE EXTRACT(YEAR FROM created_at) = 2026`) when that column is
the leading column of a B-tree index on the table. Skips reporting if the table already defines
a matching PostgreSQL functional/expression index. Requires `SchemaMetadata` (automatically
supplied by `JdbcMetadataExtractor` in `jdbc-proxy` and `spring-boot-starter`).

### `LINT_IMPLICIT_TYPE_CAST` (`order = 135`, `Severity.WARN`) *(since 0.3.0)*

Cross-references PostgreSQL column types from `SchemaMetadata` against bound `PreparedStatement`
`ParamHints.paramTypes()` (or SQL literals) to detect index-breaking implicit casts (for example
comparing a `varchar`/`text` column with an integer, or comparing `bigint`/`uuid`/`timestamptz`
against a `String` without an explicit `?::type` cast). Safe promotions (`INTEGER -> BIGINT/NUMERIC`)
and explicit parameter casts are never flagged.

### `LINT_INDEX_LEFTMOST_PREFIX` (`order = 136`, `Severity.WARN`) *(since 0.3.0)*

Flags predicates filtering on a non-leading column of a composite B-tree index (for example
filtering only by `created_at` on index `(tenant_id, created_at)`) when the leading column is
omitted and no other B-tree index leads with the filtered column.

### `LINT_UNBOUNDED_SELECT` (`order = 137`, `Severity.WARN`) *(since 0.3.0)*

Flags `SELECT` statements lacking `LIMIT`/`FETCH` and lacking aggregates/`GROUP BY` on large
tables (`pg_class.reltuples >= 100,000`, configurable via `db-optz.lint.unbounded-select-rows`).
Automatically exempts single-row point lookups constrained by `PRIMARY KEY` or `UNIQUE` equality.

### `LINT_UNINDEXED_FOREIGN_KEY` (`order = 138`, `Severity.WARN`) *(since 0.3.0)*

Flags `DELETE`/`UPDATE` on parent tables referenced by unindexed child foreign keys and `JOIN`s
traversing unindexed child foreign keys, emitting a ready-to-run `CREATE INDEX CONCURRENTLY ...`
suggestion.

### `LINT_LARGE_IN_LIST` (`order = 139`, `Severity.WARN`) *(since 0.3.0)*

Flags `IN (?, ?, ...)` lists exceeding `100` items (configurable via `db-optz.lint.large-in-list`),
recommending PostgreSQL array binding (`= ANY(?)`) to improve planning and avoid statement cache
fragmentation.

### `LINT_PII_COLUMN_ACCESS` / `GUARD_PII_COLUMN_ACCESS` (`order = 140` / `45`, module `db-optz-pack-fintech`)

Detects access to sensitive PII / financial columns (`ssn`, `national_id`, `cccd`, `tax_id`,
`card_number`, `pan`, `cvv`, `bank_account`, `iban`, `password_hash`, `*_secret`, `*_token`,
custom wildcard patterns, or columns annotated with `@dboptz:pii` in `COMMENT ON COLUMN`). When
`SchemaMetadata` is present, also flags `SELECT *` on any table containing a matching or
`@dboptz:pii`-tagged column. Defaults to advisory `LINT` (`WARN`); can be configured in strict
blocking `GUARD` mode via `PiiColumnAccessRule.strict(...)` or `db-optz.packs.fintech.pii-blocking=true`.

---

## Connection & Transaction Lifecycle Monitors (`jdbc-proxy`, *since 0.3.0*)

### `LINT_N_PLUS_ONE` (`Severity.WARN`, default `Mode.SUGGEST`)

Counts repeated identical `SELECT` statement fingerprints per borrowed `Connection` / transaction
(excluding `addBatch()`). Emits once per fingerprint per transaction when executions reach
`db-optz.transaction.n-plus-one-threshold` (default `10`).

### `GUARD_LONG_TRANSACTION` (`Severity.WARN`, default `Mode.SUGGEST`)

Monitors explicit transactions (`autoCommit = false` or `BEGIN`) across duration (including
`idle in transaction` periods checked on both subsequent statements and `commit`/`rollback`/`close`)
and statement count (`db-optz.transaction.max-duration`, default `5s`; `max-statements`, default `100`).
Set `db-optz.rules.GUARD_LONG_TRANSACTION: ENFORCE` to block further statements on runaway transactions.

---

## Async `EXPLAIN (FORMAT JSON)` Signals (`jdbc-proxy`)

All signals use planner-only `EXPLAIN (FORMAT JSON)` (and `GENERIC_PLAN` on PostgreSQL 16+),
never `EXPLAIN ANALYZE`:

- **`EXPLAIN_SEQ_SCAN`**: `Seq Scan` with `Plan Rows >= minRowsThreshold` (default `1,000`).
- **`EXPLAIN_HIGH_COST_SORT`** *(since 0.3.0)*: `Sort` / `Incremental Sort` with `Total Cost >= 500` and `Plan Rows >= minRowsThreshold`, recommending an index aligned with `Sort Key`.
- **`EXPLAIN_NESTED_LOOP_HIGH_ROWS`** *(since 0.3.0)*: `Nested Loop` with high estimated output rows (`>= 10,000`) or large outer input driving a `Seq Scan` inner child.
- **`EXPLAIN_INEFFICIENT_INDEX_FILTER`** *(since 0.3.0)*: `Index Scan` / `Index Only Scan` / `Bitmap Heap Scan` with a heavy post-index `Filter`, suggesting a composite or partial index.
- **`EXPLAIN_STALE_STATS`** *(since 0.3.0)*: Detects tables with high `pg_stat_user_tables.n_mod_since_analyze` or large drift between `n_live_tup` and planner `Seq Scan` row estimates, recommending `ANALYZE <table>`.

---

## MongoDB NoSQL Rules (`db-optz-mongo`, *since 0.5.0*)

Intercepted fail-closed at the driver boundary (`SmartMongoClientProxy`) with pre-codec depth (`32`) and node (`2,048`) DoS budgets and zero-literal `BsonShapeFingerprinter`. See [nosql/mongo/README.md](../nosql/mongo/README.md) for full configuration.

| Rule ID | Category | Summary |
|---|---|---|
| `MONGO_GUARD_EMPTY_FILTER_WRITE` | `GUARD` | Blocks empty or tautological filters (`{}`, `{$comment:...}`, `{$nor:[]}`, `{$or:[{},...]}`, `{$nin:[]}`, `{$jsonSchema:{}}`, constant-true `$expr`) on `deleteMany`, `updateMany`, `bulkWrite`, `drop`, and `runCommand`. |
| `MONGO_GUARD_NO_SERVER_JS` | `GUARD` | Recursively blocks `$where`, `$function`, `$accumulator`, `BsonJavaScript`, `mapReduce`, and `eval` across filters, pipelines, `let`, and `runCommand`. |
| `MONGO_GUARD_TENANT_ISOLATION` | `GUARD` | Enforces conjunctive `tenantId` binding + runtime `OptzTenantContext` Anti-IDOR across reads, updates, update pipelines (`$project`/`$unset`/parent dot-path overwrite), `upsert + $in`, `$lookup`/`$unionWith`/`$out`/`$merge`, `watch()`, and `estimatedDocumentCount()`. |
| `MONGO_GUARD_TENANT_INSERT_REQUIRED` | `GUARD` | Requires non-null `tenantId` matching active `OptzTenantContext` on inserts and replacements (`insertOne`, `insertMany`, `replaceOne`, `bulkWrite`). |
| `MONGO_GUARD_READ_ONLY` | `GUARD` | Blocks all write/DDL operations and `$out`/`$merge` while allowing driver heartbeats (`ping`, `hello`). |
| `MONGO_GUARD_AI_SANDBOX` | `GUARD` | Read-only Text-to-MQL sandbox enforcing inclusion-only projections, `denied-fields`, 64-bit `limit <= maxRows`, post-`$unwind`/`$facet` limit safety, `skip <= maxSkip`, and system collection denial. |
| `MONGO_LINT_UNANCHORED_REGEX` | `LINT` | Flags `$regex` lacking leading `^`, multiline `m`, top-level `^a|b`, or case-insensitive `i` without matching `Collation`. |
| `MONGO_LINT_LARGE_SKIP` | `LINT` | Flags `.skip(N)` / `$skip: N` above `db-optz.mongo.large-skip` (default `1,000`). |
| `MONGO_LINT_N_PLUS_ONE` | `LINT` | Detects repeated identical BSON shape fingerprints within `MongoOperationTracker.openScope()` or a `ClientSession` (identity-weakref tracking). |
| `MONGO_LINT_COLLSCAN` | `LINT` | Async 5-gate `QUERY_PLANNER` explain detecting `COLLSCAN` across Classic, SBE (`queryPlan`), Sharded (`SHARD_MERGE`), and Aggregation (`$cursor`) plans. |
| `MONGO_LINT_IN_MEMORY_SORT` | `LINT` | Async `QUERY_PLANNER` explain detecting blocking in-memory `SORT` / pipeline `$sort`. |
