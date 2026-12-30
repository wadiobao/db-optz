# `db-optz-pack-saas`

**Polyglot fail-closed multi-tenant isolation & runtime Anti-IDOR guard for PostgreSQL (SQL) & MongoDB (NoSQL) on Java 17+ / Spring Boot 3.**

> Part of [`db-optz`](../../README.md) • Polyglot Domain Pack (`<optional>true</optional>` on both `db-optz-sql-core` & `db-optz-mongo` — never pulls an unused DB engine!) • Auto-discovered via `java.util.ServiceLoader` (`RulePack` + `MongoRulePack`)

---

## Why This Pack?

In a shared-database multi-tenant SaaS application, a single forgotten `WHERE tenant_id = ?` in a repository query, report, CTE, or subquery exposes every customer's data.

`db-optz-pack-saas` inspects **every individual query block (`QueryScopeInfo`) and every table instance** inside each SQL statement—outer queries, CTEs, subqueries, self-joins, and multi-table joins—and blocks execution **before PostgreSQL** unless every tenant-scoped table instance is bound via a top-level conjunctive (`AND`) equality predicate (or propagated from a bound literal/parameter across `INNER JOIN`s) on its tenant column.

---

## Installation

Add alongside `db-optz-spring-boot-starter` (or `db-optz-sql-core` for plain Java):

**Maven**
```xml
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-pack-saas</artifactId>
  <version>${db-optz.version}</version>
</dependency>
```

**Gradle (Kotlin DSL)**
```kotlin
implementation("io.github.wadiobao:db-optz-pack-saas:${sqlOptzVersion}")
```

---

## Quick Start

### Option 1: Spring Boot (`application.yml`)

```yaml
db-optz:
  rules:
    GUARD_TENANT_ISOLATION: ENFORCE
    GUARD_TENANT_INSERT_REQUIRED: ENFORCE
  metadata:
    warmup-tagged-tables: true         # Pre-load @dboptz:tenant-scoped tables before serving traffic
  packs:
    saas:
      enabled: true
      tenant-column: tenant_id
      tenant-tables: [orders, invoices, customers]
      exempt-tables: [plans, currencies, flyway_schema_history]
      forbid-tenant-column-update: true
      allow-multi-tenant-in: true
      verify-tenant-context: true      # Auto-verifies bound tenant values whenever OptzTenantContext is open
      require-tenant-context: false    # Set true to fail-closed if a request forgot to bind OptzTenantContext
```

### Runtime Anti-IDOR Verification (`OptzTenantContext`)

AST checks prove that `WHERE tenant_id = ?` exists; `OptzTenantContext` goes one step further and proves that **every bound JDBC parameter (`?`), PostgreSQL `= ANY(?)` array element, and SQL literal matches the authenticated session tenant**—without storing or logging any raw user literals:

```java
@Component
public class TenantContextFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String authenticatedTenantId = resolveFromJwt(req);
        try (OptzTenantContext.Scope ignored = OptzTenantContext.open(authenticatedTenantId)) {
            chain.doFilter(req, res);
        }
    }
}
```

### Option 2: PostgreSQL Semantic Tagging (`COMMENT ON TABLE`)

Let DBAs declare tenant boundaries once in migrations (including per-table column overrides like `org_id`):

```sql
COMMENT ON TABLE orders     IS 'Customer orders @dboptz:tenant-scoped';
COMMENT ON TABLE documents  IS 'Org workspace docs @dboptz:tenant-scoped(org_id)';
COMMENT ON TABLE currencies IS 'Global lookup @dboptz:global';
```

> **Precedence & Schema Matching:** If a table carries both `@dboptz:tenant-scoped` and `@dboptz:global`, **`@dboptz:tenant-scoped` wins (fail-closed)**. Configuring `public.orders` also protects unqualified `orders`. With `db-optz.metadata.warmup-tagged-tables: true`, tagged tables are bulk-loaded after Flyway/Liquibase migrations and pinned in memory so they never expire or get evicted.

### Option 3: Plain Java / JDBC

```java
TenantIsolationRule isolation = new TenantIsolationRule(
        "tenant_id",
        List.of("orders", "invoices"),
        List.of("plans"),
        false,
        false
);
RuleRegistry registry = new RuleRegistry(List.of(
        isolation,
        new TenantInsertRequiredRule(isolation)
));
```

---

## Rules Included

| Rule ID | Engine | Category | Order | What It Enforces |
|---|---|---|---|---|
| `GUARD_TENANT_ISOLATION` | SQL | `GUARD` | `35` | Requires a bound top-level conjunctive (`AND`) equality (`=` or non-negated literal/param `IN`) on the tenant column for **every table instance** across `SELECT`, `TABLE <tbl>`, `COPY ... TO`, `UPDATE`, `DELETE`, CTEs, subqueries, self-joins, and joins; verifies bound `?`/literals against `OptzTenantContext` (Anti-IDOR); blocks unscoped mutations (`TRUNCATE`, `MERGE`, `DROP`, `COPY ... FROM`, `INSERT ... ON CONFLICT DO UPDATE`) |
| `GUARD_TENANT_INSERT_REQUIRED` | SQL | `GUARD` | `36` | Requires every `INSERT` into a tenant-scoped table to declare an explicit column list containing the tenant column matching `OptzTenantContext`, rejects literal `NULL`, blocks unverified `COPY ... FROM STDIN` |
| `MONGO_GUARD_TENANT_ISOLATION` | MongoDB | `GUARD` | `20` | Requires conjunctive `tenantId` equality on protected collections across `find`/`update`/`delete`/`replace`/`count`/`distinct`/`aggregate` (including `$lookup`/`$unionWith`/`$graphLookup`), blocks tenant field tampering, `watch()`, `renameCollection`, `estimatedDocumentCount()`, and verifies bound values against `OptzTenantContext` (Anti-IDOR) |
| `MONGO_GUARD_TENANT_INSERT_REQUIRED` | MongoDB | `GUARD` | `21` | Requires non-null `tenantId` matching active `OptzTenantContext` on `insertOne`, `insertMany`, `bulkWrite(InsertOneModel)`, `replaceOne`, and `findOneAndReplace` |

---

## Configuration Reference (`db-optz.packs.saas.*`)

| Property | Type | Default | Description |
|---|---|---|---|
| `enabled` | `boolean` | auto (`true` whenever any property under `db-optz.packs.saas.*` is configured) | Enables the SaaS pack (boolean values are strictly validated — typos like `"yes"`/`"ture"` fail fast at startup) |
| `tenant-column` | `String` | `tenant_id` | Default tenant discriminator column (overridable per table via `@dboptz:tenant-scoped(<col>)`) |
| `tenant-tables` | `List<String>` | `[]` | Explicit list of tenant-scoped tables (merged with `@dboptz:tenant-scoped` DB tags) |
| `exempt-tables` | `List<String>` | `[]` | Global/shared tables exempt from isolation (merged with `@dboptz:global` DB tags) |
| `enforce-all-tables` | `boolean` | `false` | Require tenant isolation on every table not in `exempt-tables` / `@dboptz:global` |
| `fail-closed-on-unknown-table` | `boolean` | `false` | Block queries against tables whose metadata is not cached yet (pair with `warmup-tagged-tables: true`) |
| `require-insert-column` | `boolean` | `true` | Register `GUARD_TENANT_INSERT_REQUIRED` alongside `GUARD_TENANT_ISOLATION` |
| `forbid-tenant-column-update` | `boolean` | `true` | Block `UPDATE ... SET tenant_id = ?` to prevent cross-tenant row hijacking |
| `allow-multi-tenant-in` | `boolean` | `true` | Allow `tenant_id IN (?, ?)` and `tenant_id = ANY(?)`; set `false` for strict single-tenant queries |
| `verify-tenant-context` | `boolean` | `true` | When `OptzTenantContext.open(...)` is active on the current thread, verify every SQL literal, JDBC `?` parameter, `= ANY(?)` array element, and `INSERT ... VALUES` row against the active tenant (blocks cross-tenant IDOR) |
| `require-tenant-context` | `boolean` | `false` | When `true`, block queries on tenant-scoped tables if no `OptzTenantContext` is bound on the current thread |

---

## Blocked vs. Allowed Examples (Red-Team Verified)

| SQL Statement | Result | Reason |
|---|---|---|
| `SELECT id FROM orders WHERE tenant_id = ? AND status = 'PAID'` | **Allowed** | Top-level conjunctive equality on `orders.tenant_id` |
| `SELECT o.id, i.id FROM orders o JOIN invoices i ON o.id = i.order_id AND o.tenant_id = i.tenant_id WHERE o.tenant_id = ?` | **Allowed** | Bound `WHERE o.tenant_id = ?` propagates across `INNER JOIN` equality to both instances |
| `SELECT o1.id, o2.id FROM orders o1 JOIN orders o2 ON o1.id = o2.parent_id WHERE o1.tenant_id = ?` | **Blocked** | Self-join instance `o2` is unbound (per-instance scoping prevents cross-tenant leak) |
| `SELECT o.id, i.id FROM orders o JOIN invoices i ON o.tenant_id = i.tenant_id` | **Blocked** | Unbound column-to-column equality without a literal/parameter seed cannot isolate a tenant |
| `SELECT id FROM orders WHERE tenant_id = ? OR status = 'PUBLIC'` | **Blocked** | `OR` branch bypasses tenant isolation |
| `SELECT id FROM orders WHERE tenant_id = tenant_id` *(or `(tenant_id)` / `tenant_id + 0` / `tenant_id = id`)* | **Blocked** | Tautologies, non-equality predicates, and non-bound expressions rejected |
| `SELECT id FROM orders WHERE tenant_id IN (SELECT tenant_id FROM tenants)` | **Blocked** | Subquery `IN (SELECT ...)` is not a bound literal/parameter value |
| `TABLE orders` | **Blocked** | PostgreSQL `TABLE` shorthand reads the full table without a tenant filter |
| `WITH x AS (SELECT * FROM invoices) SELECT * FROM x WHERE tenant_id = ?` | **Blocked** | Inner CTE reads `invoices` without `tenant_id` filter |
| `WITH orders AS (SELECT 1) DELETE FROM orders WHERE id = 1` | **Blocked** | DML target is always the real `orders` table (never shadowed by a CTE) |
| `SELECT id FROM orders WHERE tenant_id = ? AND id IN (SELECT order_id FROM invoices)` | **Blocked** | Nested subquery reads `invoices` without `tenant_id` filter |
| `SELECT o.id FROM orders o LEFT JOIN invoices i ON o.id = i.order_id AND o.tenant_id = i.tenant_id WHERE o.tenant_id = ?` | **Allowed** | Directed `LEFT JOIN` propagation (`left → right` only) isolates nullable right table safely (Hibernate/JPA compatible) |
| `SELECT o.id FROM orders o LEFT JOIN invoices i ON o.id = i.order_id AND i.tenant_id = ?` | **Blocked** | `LEFT JOIN` never propagates backward (`right → left`); `orders` remains unconstrained |
| `UPDATE orders SET tenant_id = ?, status = 'PAID' WHERE id = ? AND tenant_id = ?` | **Blocked** | Reassigning `tenant_id` in `UPDATE SET` is forbidden (`forbid-tenant-column-update: true`) |
| `UPDATE orders o SET status = 'X' FROM invoices i WHERE o.id = i.order_id AND o.tenant_id = ?` | **Blocked** | Auxiliary `FROM`/`USING` table `invoices` is unconstrained |
| `TRUNCATE orders` / `MERGE INTO orders ...` / `INSERT INTO orders (tenant_id, id) VALUES (?, ?) ON CONFLICT (id) DO UPDATE ...` | **Blocked** | Unscoped bulk/upsert mutations can overwrite another tenant's rows |
| `INSERT INTO orders (tenant_id, total) VALUES (?, ?)` | **Allowed** | Explicit column list includes `tenant_id` |
| `INSERT INTO orders (tenant_id, total) VALUES (NULL, 100)` | **Blocked** | Literal `NULL` for tenant column rejected |
| `INSERT INTO orders VALUES (?, ?)` | **Blocked** | Positional `INSERT` omits explicit column list |

---

## Documentation & License

- [Root README](../../README.md) • [Full Rule Reference](../../docs/rules.md) • [Security Limitations](../../docs/limitations.md)
- Licensed under [Apache-2.0](../../LICENSE).
