# `db-optz-mongo` — NoSQL MongoDB Guard, Linter & Async Explain Adapter

Native MongoDB adapter built directly on `db-optz-kernel` (**zero `java.sql.*`, zero JSqlParser, zero Spring dependencies**). Intercepts MongoDB Sync Driver interfaces (`MongoClient`, `MongoDatabase`, `MongoCollection`, lazy `FindIterable`, `AggregateIterable`, `DistinctIterable`, `MapReduceIterable`) **fail-closed before BSON leaves the JVM**, while sharing the exact same `OptzTenantContext`, `OptzBypass`, `RuntimeControl` (`/actuator/dboptz`), SIEM `AuditLogListener`, Micrometer metrics, and `@AssertDbOptzClean` JUnit gate with SQL modules.

---

## Installation

Add `db-optz-mongo` alongside your existing `spring-boot-starter-data-mongodb` (or `mongodb-driver-sync`) and `db-optz-spring-boot-starter`:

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
```

> `mongodb-driver-sync` is declared `<optional>true</optional>` so `db-optz-mongo` always respects the driver version managed by your Spring Boot BOM.

---

## Built-in Rules (11 Rule IDs)

| Rule ID | Category | Default Behavior | What It Protects Against |
|---|---|---|---|
| `MONGO_GUARD_EMPTY_FILTER_WRITE` | `GUARD` | Active | Blocks `deleteMany`/`updateMany`/`drop`/`bulkWrite`/`runCommand` with empty or tautological filters (`{}`, `{$comment:...}`, `{$and:[]}`, `{$nor:[]}`, `{$or:[{},...]}`, `{_id:{$ne:null}}`, `{$jsonSchema:{}}`, constant-true `$expr`). |
| `MONGO_GUARD_NO_SERVER_JS` | `GUARD` | Active | Recursively blocks `$where`, `$function`, `$accumulator`, `BsonJavaScript`, `mapReduce`, and `runCommand({eval:...})` across filters, updates, `arrayFilters`, `$facet`, `$lookup.pipeline`, and `$unionWith.pipeline`. |
| `MONGO_GUARD_TENANT_ISOLATION` | `GUARD` | Opt-in (`tenant.enabled`) | Requires conjunctive `tenantId` equality on reads/updates/deletes/replaces/counts/distincts/aggregations (including `$lookup`/`$unionWith`/`$graphLookup`), blocks tenant field tampering (`$set`/`$unset`/`$rename`/pipeline updates/upsert `$setOnInsert`), blocks `estimatedDocumentCount()`, and verifies bound values against `OptzTenantContext` (Anti-IDOR). |
| `MONGO_GUARD_TENANT_INSERT_REQUIRED` | `GUARD` | Opt-in (`tenant.enabled`) | Requires non-null `tenantId` matching active `OptzTenantContext` on every `insertOne`, `insertMany`, `bulkWrite(InsertOneModel)`, `replaceOne`, and `findOneAndReplace`. |
| `MONGO_GUARD_READ_ONLY` | `GUARD` | Opt-in (`read-only` or rule override) | Blocks all data/schema writes (including `$out`/`$merge` and mutating `runCommand`) while safely allowing driver heartbeats (`ping`, `hello`, `isMaster`, `buildInfo`, transaction commits/aborts). |
| `MONGO_GUARD_AI_SANDBOX` | `GUARD` | Opt-in (`ai-sandbox.enabled`) | Read-only Text-to-MQL sandbox: collection allowlist/denylist, denies `$out`/`$merge`/`$documents`/admin stages/execution-level `explain`, enforces `limit <= maxRows`, `skip <= maxSkip`, `pipelineStages`, `$lookup` budget, and blocks projecting sensitive `deniedFields`. |
| `MONGO_LINT_UNANCHORED_REGEX` | `LINT` | Active | Warns on `$regex` without leading `^`, leading `^.*`/`^.+`, multiline `m`, or case-insensitive `i` without matching `Collation`. |
| `MONGO_LINT_LARGE_SKIP` | `LINT` | Active | Warns when `.skip(N)` or `$skip: N` exceeds `db-optz.mongo.large-skip` (default `1000`). |
| `MONGO_LINT_N_PLUS_ONE` | `LINT` | Active (`threshold=10`) | Detects repeated identical literal-free BSON shape fingerprints within `MongoOperationTracker.openScope()` or a `ClientSession` transaction (auto-checked by `@AssertDbOptzClean`). |
| `MONGO_LINT_COLLSCAN` | `LINT` | Opt-in (`explain.enabled`) | Background 5-gate backpressure `QUERY_PLANNER` explain detecting `COLLSCAN` across Classic, SBE (`queryPlan`), Sharded, and Aggregation (`$cursor`) plans. |
| `MONGO_LINT_IN_MEMORY_SORT` | `LINT` | Opt-in (`explain.enabled`) | Background `QUERY_PLANNER` explain detecting blocking in-memory `SORT` / pipeline `$sort`. |

---

## Spring Boot Configuration Example

```yaml
db-optz:
  default-mode: OBSERVE
  rules:
    MONGO_GUARD_EMPTY_FILTER_WRITE: ENFORCE
    MONGO_GUARD_NO_SERVER_JS: ENFORCE
    MONGO_GUARD_TENANT_ISOLATION: ENFORCE
    MONGO_GUARD_TENANT_INSERT_REQUIRED: ENFORCE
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
