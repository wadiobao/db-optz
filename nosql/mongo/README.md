# `db-optz-mongo` — NoSQL MongoDB Guard, Linter & Async Explain Plugin

Native MongoDB Database Plugin built directly on `db-optz-kernel` (**zero `java.sql.*`, zero JSqlParser, zero Spring dependencies**). Intercepts MongoDB Sync Driver interfaces (`MongoClient`, `MongoDatabase`, `MongoCollection`, lazy `FindIterable`, `AggregateIterable`, `DistinctIterable`, `MapReduceIterable`) **fail-closed before BSON leaves the JVM**, while sharing the exact same `OptzTenantContext`, `OptzBypass`, `RuntimeControl` (`/actuator/dboptz`), SIEM `AuditLogListener`, Micrometer metrics, and `@AssertDbOptzClean` JUnit gate with SQL plugins.

---

## Installation (Zero SQL / Zero JSqlParser)

Add `db-optz-spring-boot-starter` (pure-kernel) + `db-optz-mongo` alongside your existing `spring-boot-starter-data-mongodb` (or `mongodb-driver-sync`). Add optional polyglot Domain Packs only if you need Multi-Tenant Anti-IDOR or AI Sandbox rules:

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

<!-- Optional Axis-2 Polyglot Domain Packs (auto-discovered via MongoRulePack SPI) -->
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-pack-saas</artifactId>
  <version>0.5.0-SNAPSHOT</version>
</dependency>
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-pack-ai-sandbox</artifactId>
  <version>0.5.0-SNAPSHOT</version>
</dependency>
```

> `mongodb-driver-sync` is declared `<optional>true</optional>` so `db-optz-mongo` always respects the driver version managed by your Spring Boot BOM.

---

## Core Built-in Rules (10 Universal Rules)

| Rule ID | Category | Default Behavior | What It Protects Against |
|---|---|---|---|
| `MONGO_GUARD_EMPTY_FILTER_WRITE` | `GUARD` | Active | Blocks `deleteMany`/`updateMany`/`drop`/`bulkWrite`/`runCommand` with empty or tautological filters (`{}`, `{$comment:...}`, `{$and:[]}`, `{$nor:[]}`, `{$or:[{},...]}`, `{_id:{$ne:null}}`, `{$jsonSchema:{}}`, constant-true `$expr`). |
| `MONGO_GUARD_NO_SERVER_JS` | `GUARD` | Active | Recursively blocks `$where`, `$function`, `$accumulator`, `BsonJavaScript`, `mapReduce`, and `runCommand({eval:...})` across filters, updates, `arrayFilters`, `let`, `$facet`, `$lookup.pipeline`, and `$unionWith.pipeline`. |
| `MONGO_GUARD_READ_ONLY` | `GUARD` | Opt-in (`read-only` or rule override) | Blocks all data/schema writes (including `$out`/`$merge`, DDL, and mutating `runCommand`) while safely allowing driver heartbeats (`ping`, `hello`, `isMaster`, `buildInfo`, transaction commits/aborts). |
| `MONGO_LINT_UNANCHORED_REGEX` | `LINT` | Active | Warns on `$regex` without leading `^`, leading `^.*`/`^.+`, multiline `m`, or case-insensitive `i` without matching `Collation`. |
| `MONGO_LINT_LARGE_SKIP` | `LINT` | Active | Warns when `.skip(N)` or `$skip: N` exceeds `db-optz.mongo.large-skip` (default `1000`). |
| `MONGO_LINT_N_PLUS_ONE` | `LINT` | Active (`threshold=10`) | Detects repeated identical literal-free BSON shape fingerprints within `MongoOperationTracker.openScope()` or a `ClientSession` transaction (auto-checked by `@AssertDbOptzClean`). |
| `MONGO_LINT_COLLSCAN` | `LINT` | Opt-in (`explain.enabled`) | Background 5-gate backpressure `QUERY_PLANNER` explain detecting `COLLSCAN` across Classic, SBE (`queryPlan`), Sharded, and Aggregation (`$cursor`) plans. |
| `MONGO_LINT_IN_MEMORY_SORT` | `LINT` | Opt-in (`explain.enabled`) | Background `QUERY_PLANNER` explain detecting blocking in-memory `SORT` / pipeline `$sort`. |
| `MONGO_OPT_ESR_VIOLATION` | `LINT` | Opt-in (`explain.enabled`) | Background `QUERY_PLANNER` explain (forwarding `let` & `collation`) detecting a blocking in-memory `SORT` over a B-tree `IXSCAN` (ESR index order violation) and suggesting an exact `createIndex(...)` ordered `Equality → Sort → Range` (placing multi-value `$in` after Sort). |
| `MONGO_OPT_UNCOVERED_MISSING_ID_EXCLUSION` | `LINT` | Opt-in (`explain.enabled`) | Background `QUERY_PLANNER` explain detecting a `FETCH` over a non-multikey B-tree `IXSCAN` (without residual `FETCH.filter`, computed expressions, or dotted paths) where all projected top-level fields are already indexed and adding `_id: 0` unlocks a `PROJECTION_COVERED` index-only scan. |

## Optional Domain Pack Rules (`MongoRulePack` SPI)

Auto-discovered via `java.util.ServiceLoader` (`META-INF/services/io.github.wadiobao.dboptz.mongo.api.pack.MongoRulePack`). Enabling `db-optz.mongo.tenant.enabled=true` or `db-optz.mongo.ai-sandbox.enabled=true` without the matching pack JAR **fails fast at startup** to prevent silent fail-open:

| Rule ID | Plugin Artifact | What It Protects Against |
|---|---|---|
| `MONGO_GUARD_TENANT_ISOLATION` | [`db-optz-pack-saas`](../../packs/saas/README.md) | Requires conjunctive `tenantId` equality on reads/updates/deletes/replaces/counts/distincts/aggregations (including `$lookup`/`$unionWith`/`$graphLookup`), blocks tenant field tampering & `estimatedDocumentCount()`, and verifies bound values against `OptzTenantContext` (Anti-IDOR). |
| `MONGO_GUARD_TENANT_INSERT_REQUIRED` | [`db-optz-pack-saas`](../../packs/saas/README.md) | Requires non-null `tenantId` matching active `OptzTenantContext` on every `insertOne`, `insertMany`, `bulkWrite(InsertOneModel)`, `replaceOne`, and `findOneAndReplace`. |
| `MONGO_GUARD_AI_SANDBOX` | [`db-optz-pack-ai-sandbox`](../../packs/ai-sandbox/README.md) | Fail-closed Text-to-MQL sandbox: collection allowlist/denylist, denies `$out`/`$merge`/`$documents`/admin stages/metadata commands/`explain`, enforces `limit <= maxRows`, `skip <= maxSkip`, `pipelineStages`, `$lookup` budget, and blocks leaking sensitive `deniedFields` across projections, aliases, filters, and `distinct`. |
| `MONGO_OPT_*` (6 rules) | [`db-optz-pack-optimizer`](../../packs/optimizer/README.md) | Opt-in (`db-optz.packs.optimizer.enabled=true`) deep MongoDB 5–8 advisories: `MONGO_OPT_UNINDEXED_LOOKUP`, `MONGO_OPT_STAGE_ORDER`, `MONGO_OPT_PIPELINE_LOOKUP_NO_MATCH`, `MONGO_OPT_FACET_NO_PRIOR_MATCH`, `MONGO_OPT_MISSING_PROJECTION`, `MONGO_OPT_LATE_PROJECT`. |

---

## Spring Boot Configuration Example

```yaml
db-optz:
  default-mode: OBSERVE
  rules:
    MONGO_GUARD_EMPTY_FILTER_WRITE: ENFORCE
    MONGO_GUARD_NO_SERVER_JS: ENFORCE
    MONGO_GUARD_TENANT_ISOLATION: ENFORCE        # requires db-optz-pack-saas
    MONGO_GUARD_TENANT_INSERT_REQUIRED: ENFORCE  # requires db-optz-pack-saas
  mongo:
    enabled: true
    max-bson-depth: 32
    max-bson-nodes: 2048
    large-skip: 1000
    n-plus-one-threshold: 10
    tenant:
      enabled: true
      tenant-field: tenantId
      tenant-collections: [orders, invoices, customers]
      exempt-collections: [public_*]
      forbid-tenant-field-update: true
      verify-tenant-context: true
      require-tenant-context: true
    explain:
      enabled: true
      sample-rate: 0.1
      max-per-minute: 60
      max-concurrent: 2
      max-time: 500ms
```

### Runtime Anti-IDOR with `OptzTenantContext`

Bind the authenticated tenant once in a servlet filter or request interceptor — works identically across both PostgreSQL/JDBC and MongoDB in polyglot services:

```java
try (OptzTenantContext.Scope ignored = OptzTenantContext.open(authenticatedTenantId);
     MongoOperationTracker.Scope n1 = MongoOperationTracker.openScope()) {
    filterChain.doFilter(request, response);
}
```
