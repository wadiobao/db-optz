# `db-optz-pack-fintech`

**Fail-closed financial ledger immutability, atomic balance concurrency protection, PII anti-exfiltration, and SIEM audit trails for PostgreSQL & Spring Boot 3.**

> Part of [`db-optz`](../../README.md) • Zero extra runtime dependencies beyond `db-optz-sql-core` • Auto-discovered via `java.util.ServiceLoader`

---

## Why This Pack?

Financial systems rely on four non-negotiable invariants that ORM code and ad-hoc hotfixes routinely violate:

1. **Append-only ledgers:** Double-entry ledger tables must only accept new rows (`INSERT`) and compensating reversals—never `UPDATE`, `DELETE`, `TRUNCATE`, `INSERT ... ON CONFLICT DO UPDATE`, or write CTEs.
2. **Atomic balance concurrency:** Monetary balance updates must never execute blind overwrites (`SET balance = ?`), unguarded debits (`SET balance = balance - ?` without `AND balance >= ?`), non-incremented/multi-value optimistic locks, or unscoped `ON CONFLICT DO UPDATE` / `MERGE` writes—preventing lost updates and negative-balance double-spends.
3. **PII / PCI-DSS column & bulk-export hygiene:** Sensitive columns (`ssn`, `cccd`, `pan`, `cvv`, `iban`, `password_hash`, `*_secret`) must never be silently leaked via `SELECT *`, `TABLE <tbl>`, `RETURNING *`, whole-row projections (`SELECT u FROM users u`, `row_to_json(u)`), or unbounded bulk-export `SELECT`s without `LIMIT` or PK/unique point-lookup.
4. **Unthrottled SIEM audit trails:** Even legitimate KYC/support PII reads must emit an unthrottled `AUDIT_PII_READ` event to `AuditLogListener` JSON SIEM logs for PCI-DSS and Decree 13 compliance.

---

## Installation

Add alongside `db-optz-spring-boot-starter` (or `db-optz-sql-core` for plain Java):

**Maven**
```xml
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-pack-fintech</artifactId>
  <version>${db-optz.version}</version>
</dependency>
```

**Gradle (Kotlin DSL)**
```kotlin
implementation("io.github.wadiobao:db-optz-pack-fintech:${dbOptzVersion}")
```

---

## Quick Start

### Option 1: Spring Boot (`application.yml`)

```yaml
db-optz:
  rules:
    GUARD_LEDGER_APPEND_ONLY: ENFORCE
    GUARD_BALANCE_ATOMIC_UPDATE: ENFORCE
    GUARD_PII_BULK_EXPORT: ENFORCE
    GUARD_PII_COLUMN_ACCESS: ENFORCE   # or LINT_PII_COLUMN_ACCESS: SUGGEST
    AUDIT_PII_READ: AUDIT
  metadata:
    warmup-tagged-tables: true         # Required if relying on @dboptz:* DB comments
  packs:
    fintech:
      ledger-tables: [ledger_entries, journal_entries]
      use-schema-tags: true            # Honors @dboptz:append-only & @dboptz:balance
      balance-columns: [wallets.balance, accounts.available_balance]
      optimistic-lock-columns: [version, opt_lock, lock_version]
      pii-enabled: true
      pii-blocking: false              # true -> GUARD_PII_COLUMN_ACCESS; false -> LINT_PII_COLUMN_ACCESS
      pii-columns: [ssn, cccd, pan, cvv, iban, "*_secret", "*_token"]
      pii-max-export-rows: 100         # Registers GUARD_PII_BULK_EXPORT
      pii-audit-reads: true            # Registers AUDIT_PII_READ (always forwarded to SIEM JSON)
      pii-ignore-count-and-null-checks: true # Avoids false positives on COUNT(cccd) / IS NOT NULL
```

### Option 2: PostgreSQL Semantic Tagging (`COMMENT ON`)

Annotate tables and columns once in your database migrations instead of duplicating names in YAML:

```sql
COMMENT ON TABLE ledger_entries IS 'Immutable double-entry ledger @dboptz:append-only';
COMMENT ON COLUMN wallets.balance IS 'Wallet balance @dboptz:balance';
COMMENT ON COLUMN users.national_code IS 'Government ID @dboptz:pii';
```

### Option 3: Plain Java / JDBC

```java
RuleRegistry registry = new RuleRegistry(List.of(
        LedgerAppendOnlyRule.of("ledger_entries"),
        BalanceAtomicUpdateRule.of("wallets.balance"),
        new PiiBulkExportGuardRule(PiiColumnAccessRule.DEFAULT_PII_PATTERNS, 100),
        new PiiReadAuditRule(PiiColumnAccessRule.DEFAULT_PII_PATTERNS),
        PiiColumnAccessRule.strict(PiiColumnAccessRule.DEFAULT_PII_PATTERNS, true)
));
```

---

## Rules Included

| Rule ID | Category | Order | What It Protects |
|---|---|---|---|
| `GUARD_LEDGER_APPEND_ONLY` | `GUARD` | `40` | Blocks `UPDATE`, `DELETE`, `INSERT ... ON CONFLICT DO UPDATE`, `TRUNCATE`, `MERGE`, `DROP`, `ALTER`, `SELECT ... INTO`, write CTEs (even when a CTE shares the ledger's name), and opaque statements targeting configured (`public.ledger_entries` also matches unqualified `ledger_entries`) or `@dboptz:append-only` tables |
| `GUARD_BALANCE_ATOMIC_UPDATE` | `GUARD` | `42` | Blocks non-atomic `UPDATE`, `ON CONFLICT DO UPDATE`, `MERGE`, and unscoped mutations on configured `balance-columns` or `@dboptz:balance` columns unless protected by optimistic locking (`SET ..., version = version + 1 WHERE ... AND version = ?`) or strict atomic relative debit with a conjunctive lower-bound guard (`SET balance = balance - ? WHERE ... AND balance >= ?`) |
| `GUARD_PII_COLUMN_ACCESS` | `GUARD` | `45` | Blocking (`ERROR`) PII detection enabled when `pii-blocking: true` or `PiiColumnAccessRule.strict(...)`; **fails closed** on `SELECT *` / `TABLE` / `COPY ... TO` / `RETURNING *` / whole-row projections when schema metadata is unavailable |
| `GUARD_PII_BULK_EXPORT` | `GUARD` | `46` | Blocks `SELECT`, DML `RETURNING`, and `COPY ... TO` queries returning PII columns (failing closed on `SELECT *`/`TABLE`/`COPY` without metadata) unless bounded by an outer static literal `LIMIT <= pii-max-export-rows` or a single-table non-partial, non-expression primary-key / unique-index point lookup verified via `SchemaMetadata` |
| `LINT_PII_COLUMN_ACCESS` | `LINT` | `140` | Advisory (`WARN`) detection of direct PII column reads, `SELECT *`, `TABLE <tbl>`, `RETURNING *`, and whole-row projections (`SELECT u`, `row_to_json(u)`) on tables containing PII columns (glob patterns + `@dboptz:pii` column tags) |
| `AUDIT_PII_READ` | `LINT` | `145` | Emits an unthrottled `Severity.INFO` compliance audit event whenever an allowed `SELECT`, DML `RETURNING`, or `COPY ... TO` returns PII columns; `FindingPublisher` and `AuditLogListener` unconditionally deliver all `AUDIT_*` events to SIEM JSON logs regardless of `minSeverity` or log throttling |

---

## Configuration Reference (`db-optz.packs.fintech.*`)

| Property | Type | Default | Description |
|---|---|---|---|
| `enabled` | `boolean` | `true` | Master toggle for the Fintech pack |
| `ledger-tables` | `List<String>` | `[]` | Append-only ledger table names (bare or `schema.table`) |
| `use-schema-tags` | `boolean` | `false` | Register `GUARD_LEDGER_APPEND_ONLY` and `GUARD_BALANCE_ATOMIC_UPDATE` even when YAML lists are empty (driven by `@dboptz:append-only` and `@dboptz:balance` DB comments) |
| `balance-columns` | `List<String>` | `[]` | Protected balance columns (`table.column` or bare `column`) enforced by `GUARD_BALANCE_ATOMIC_UPDATE` |
| `optimistic-lock-columns` | `List<String>` | `[version, opt_lock, lock_version]` | Column names accepted as optimistic concurrency predicates (`AND <col> = ?`) |
| `pii-enabled` | `boolean` | `false` | Enable PII column access detection |
| `pii-blocking` | `boolean` | `false` | `true` registers blocking `GUARD_PII_COLUMN_ACCESS`; `false` registers advisory `LINT_PII_COLUMN_ACCESS` |
| `pii-columns` | `List<String>` | `DEFAULT_PII_PATTERNS` | Exact column names or ReDoS-free `*` wildcard globs (`*_secret`, `card_*`) |
| `pii-max-export-rows` | `long` | *(disabled)* | When set `> 0`, registers `GUARD_PII_BULK_EXPORT` requiring outer literal `LIMIT <= N` or PK/unique point lookup |
| `pii-audit-reads` | `boolean` | `false` | When `true`, registers `AUDIT_PII_READ` for unconditional SIEM audit logging of allowed PII reads |
| `pii-ignore-count-and-null-checks` | `boolean` | `false` | When `true`, ignores pure `COUNT(col)` and `WHERE col IS [NOT] NULL` in `PiiColumnAccessRule` while still inspecting value-returning projections, `CASE WHEN` oracles, `SELECT *`, and DML `RETURNING` |

---

## Blocked vs. Allowed Examples

| SQL Statement | Result | Reason |
|---|---|---|
| `INSERT INTO ledger_entries (id, amount) VALUES (?, ?)` | **Allowed** | Append-only insert |
| `INSERT INTO ledger_entries (id, amount) VALUES (?, ?) ON CONFLICT (id) DO UPDATE SET amount = EXCLUDED.amount` | **Blocked** | Upsert mutates immutable ledger row |
| `UPDATE wallets SET balance = ? WHERE id = ?` | **Blocked** | Blind overwrite on balance column risks lost update |
| `UPDATE wallets SET balance = balance - ? WHERE id = ?` | **Blocked** | Relative debit missing conjunctive `balance >= ?` guard or optimistic lock |
| `UPDATE wallets SET balance = balance - ? WHERE id = ? AND balance >= ?` | **Allowed** | Atomic guarded debit |
| `UPDATE wallets SET balance = ?, version = version + 1 WHERE id = ? AND version = ?` | **Allowed** | Optimistic concurrency lock checked (single-value) and version incremented |
| `SELECT cccd FROM customers` *(with `pii-max-export-rows: 100`)* | **Blocked** | Unbounded PII bulk export |
| `SELECT cccd FROM customers WHERE id IN (?, ?)` | **Blocked** | Multi-row `IN` is not a single-row PK point lookup |
| `SELECT cccd FROM customers WHERE id = ?` *(with PK metadata)* | **Allowed + Audited** | Single-row PK point lookup; emits `AUDIT_PII_READ` to SIEM JSON |
| `SELECT COUNT(cccd) FROM customers WHERE cccd IS NOT NULL` *(with `pii-ignore-count-and-null-checks: true`)* | **Allowed** | Cardinality/nullability check returns no PII values |
| `SELECT CASE WHEN cccd LIKE '0%' THEN 1 ELSE 0 END FROM customers` | **Blocked / Flagged** | `CASE WHEN` oracle leaks PII values |
| `SELECT * FROM users` / `TABLE users` / `UPDATE users SET name = ? RETURNING *` | **Blocked / Flagged** | Wildcard & whole-row projections expose PII columns |

---

## Documentation & License

- [Root README](../../README.md) • [Full Rule Reference](../../docs/rules.md) • [Security Limitations](../../docs/limitations.md)
- Licensed under [Apache-2.0](../../LICENSE).
