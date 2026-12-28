# `sql-optz-pack-fintech`

**Fail-closed financial ledger immutability and PII column access protection for PostgreSQL & Spring Boot 3.**

> Part of [`sql-optz`](../../README.md) • Zero extra runtime dependencies beyond `sql-optz-core` • Auto-discovered via `java.util.ServiceLoader`

---

## Why This Pack?

Financial systems rely on two non-negotiable invariants that ORM code and ad-hoc hotfixes routinely violate:

1. **Append-only ledgers:** Double-entry ledger tables must only accept new rows (`INSERT`) and compensating reversals—never `UPDATE`, `DELETE`, `TRUNCATE`, `INSERT ... ON CONFLICT DO UPDATE`, or write CTEs.
2. **PII / PCI-DSS column hygiene:** Sensitive columns (`ssn`, `pan`, `cvv`, `iban`, `password_hash`, `*_secret`) must never be silently leaked via `SELECT *`, `TABLE <tbl>`, `RETURNING *`, whole-row projections (`SELECT u FROM users u`, `row_to_json(u)`), aliased CTEs, or unapproved read paths.

---

## Installation

Add alongside `sql-optz-spring-boot-starter` (or `sql-optz-core` for plain Java):

**Maven**
```xml
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>sql-optz-pack-fintech</artifactId>
  <version>${sql-optz.version}</version>
</dependency>
```

**Gradle (Kotlin DSL)**
```kotlin
implementation("io.github.wadiobao:sql-optz-pack-fintech:${sqlOptzVersion}")
```

---

## Quick Start

### Option 1: Spring Boot (`application.yml`)

```yaml
sql-optz:
  rules:
    GUARD_LEDGER_APPEND_ONLY: ENFORCE
    GUARD_PII_COLUMN_ACCESS: ENFORCE   # or LINT_PII_COLUMN_ACCESS: SUGGEST
  metadata:
    warmup-tagged-tables: true         # Required if relying on @sqloptz:* DB comments
  packs:
    fintech:
      ledger-tables: [ledger_entries, journal_entries]
      use-schema-tags: true            # Also honor @sqloptz:append-only on PostgreSQL tables
      pii-enabled: true
      pii-blocking: false              # true -> GUARD_PII_COLUMN_ACCESS; false -> LINT_PII_COLUMN_ACCESS
      pii-columns: [ssn, pan, cvv, iban, "*_secret", "*_token"]
```

> Legacy `sql-optz.fintech.*` properties continue to work via an automatic compatibility bridge (with a deprecation warning).

### Option 2: PostgreSQL Semantic Tagging (`COMMENT ON`)

Annotate tables and columns once in your database migrations instead of duplicating names in YAML:

```sql
COMMENT ON TABLE ledger_entries IS 'Immutable double-entry ledger @sqloptz:append-only';
COMMENT ON COLUMN users.national_code IS 'Government ID @sqloptz:pii';
```

### Option 3: Plain Java / JDBC

```java
RuleRegistry registry = new RuleRegistry(List.of(
        LedgerAppendOnlyRule.of("ledger_entries"),
        PiiColumnAccessRule.strict(PiiColumnAccessRule.DEFAULT_PII_PATTERNS)
));
```

---

## Rules Included

| Rule ID | Category | Order | What It Protects |
|---|---|---|---|
| `GUARD_LEDGER_APPEND_ONLY` | `GUARD` | `40` | Blocks `UPDATE`, `DELETE`, `INSERT ... ON CONFLICT DO UPDATE`, `TRUNCATE`, `MERGE`, `DROP`, `ALTER`, `SELECT ... INTO`, write CTEs (even when a CTE shares the ledger's name), and opaque statements targeting configured (`public.ledger_entries` also matches unqualified `ledger_entries`) or `@sqloptz:append-only` tables |
| `LINT_PII_COLUMN_ACCESS` | `LINT` | `140` | Advisory (`WARN`) detection of direct PII column reads, `SELECT *`, `TABLE <tbl>`, `RETURNING *`, and whole-row projections (`SELECT u`, `row_to_json(u)`) on tables containing PII columns (glob patterns + `@sqloptz:pii` column tags) |
| `GUARD_PII_COLUMN_ACCESS` | `GUARD` | `45` | Blocking (`ERROR`) variant enabled when `pii-blocking: true` or `PiiColumnAccessRule.strict(...)`; **fails closed** on `SELECT *` / `TABLE` / `RETURNING *` / whole-row projections when schema metadata is unavailable |

---

## Configuration Reference (`sql-optz.packs.fintech.*`)

| Property | Type | Default | Description |
|---|---|---|---|
| `enabled` | `boolean` | `true` | Master toggle for the Fintech pack |
| `ledger-tables` | `List<String>` | `[]` | Append-only ledger table names (bare or `schema.table`) |
| `use-schema-tags` | `boolean` | `false` | Register `GUARD_LEDGER_APPEND_ONLY` even when `ledger-tables` is empty (driven by `@sqloptz:append-only` DB comments) |
| `pii-enabled` | `boolean` | `false` | Enable PII column access detection |
| `pii-blocking` | `boolean` | `false` | `true` registers blocking `GUARD_PII_COLUMN_ACCESS`; `false` registers advisory `LINT_PII_COLUMN_ACCESS` |
| `pii-columns` | `List<String>` | `DEFAULT_PII_PATTERNS` | Exact column names or ReDoS-free `*` wildcard globs (`*_secret`, `card_*`) |

---

## Blocked vs. Allowed Examples

| SQL Statement | Result | Reason |
|---|---|---|
| `INSERT INTO ledger_entries (id, amount) VALUES (?, ?)` | **Allowed** | Append-only insert |
| `INSERT INTO ledger_entries (id, amount) VALUES (?, ?) ON CONFLICT (id) DO NOTHING` | **Allowed** | Does not mutate existing rows |
| `INSERT INTO ledger_entries (id, amount) VALUES (?, ?) ON CONFLICT (id) DO UPDATE SET amount = EXCLUDED.amount` | **Blocked** | Upsert mutates immutable ledger row |
| `WITH x AS (DELETE FROM ledger_entries WHERE id = 1 RETURNING *) SELECT * FROM x` | **Blocked** | Write hidden inside CTE |
| `WITH ledger_entries AS (SELECT 1) DELETE FROM ledger_entries WHERE id = 1` | **Blocked** | DML target is always the real table, never shadowed by a CTE |
| `DELETE FROM ledger_entries WHERE id = 1` *(configured as `public.ledger_entries`)* | **Blocked** | `public.<table>` configuration matches unqualified references |
| `WITH u AS (SELECT 1) SELECT u.ssn FROM users AS u` | **Blocked** | Real table alias shadowing CTE cannot hide PII column |
| `SELECT * FROM users WHERE id = ?` *(when `users.ssn` exists in schema)* | **Flagged / Blocked** | `SELECT *` exposes PII column (fails closed in strict mode if metadata is missing) |
| `TABLE users` / `SELECT u FROM users u` / `SELECT row_to_json(u) FROM users u` | **Flagged / Blocked** | PostgreSQL shorthand & whole-row projections expose all columns including PII |
| `UPDATE users SET name = ? WHERE id = ? RETURNING *` | **Flagged / Blocked** | `RETURNING *` leaks PII columns in DML output |

---

## Documentation & License

- [Root README](../../README.md) • [Full Rule Reference](../../docs/rules.md) • [Security Limitations](../../docs/limitations.md)
- Licensed under [Apache-2.0](../../LICENSE).
