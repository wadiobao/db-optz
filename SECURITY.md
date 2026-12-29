# Security Policy

## Supported Versions

Security fixes and dependency CVE patches are applied to the latest minor release line:

| Version | Java | Spring Boot | PostgreSQL | Supported |
|---|---|---|---|---|
| `0.5.x` (`db-optz`) | 17+ | 3.x (3.5.x tested) | 15 / 16 / 17 | Yes |
| `0.4.x` (`sql-optz`) | 17+ | 3.x | 15 / 16 / 17 | Security fixes only |

## Security Model & Scope

`db-optz` is a **defense-in-depth JDBC layer**, not a replacement for parameterized queries (`PreparedStatement`) or PostgreSQL database roles/privileges (`GRANT`, `REVOKE`, Row-Level Security).

Please review [docs/limitations.md](docs/limitations.md) for documented parser boundaries and known PostgreSQL constructs that intentionally fail closed.

### Security Guarantees Maintained by `db-optz`

- **Fail-closed on enforcing `GUARD` rules**: Unparseable SQL, parser timeouts, oversized statements, and internal analysis errors throw `SqlGuardViolationException` (`SO002` / `SO003`) before the statement reaches PostgreSQL.
- **Zero SQL literal leakage**: `Finding`, `SqlGuardViolationException`, `AuditLogListener`, and `ParamHints` never store or log raw SQL text or bound parameter values.
- **No SQL-comment escape hatches**: Bypass is intentionally restricted to programmatic Java (`OptzBypass`) or Spring AOP (`@DbOptzBypass`) scopes so untrusted SQL input can never inject a bypass directive. Every bypass emits an `ENGINE_BYPASS` audit finding and increments `dboptz.bypass.total`.
- **Planner-only async `EXPLAIN`**: `AsyncExplainAnalyzer` strictly executes `EXPLAIN (FORMAT JSON)` and never executes `EXPLAIN ANALYZE`.

## Reporting a Vulnerability

If you discover a guard bypass, SQL literal leakage bug, parser DoS vector, or dependency vulnerability:

1. **Do not open a public GitHub issue** with exploit details.
2. Report it privately via [GitHub Security Advisories](https://github.com/wadiobao/db-optz/security/advisories/new) on `wadiobao/db-optz`.
3. Include:
   - Affected `db-optz` version and active rule configuration (`Mode`, `strict-semicolon`, `ParserConfig`).
   - Minimal reproducing SQL statement or JUnit test case.
   - Expected vs. actual `RuleEngine.evaluate(...)` outcome.

### Response Timeline

- **Acknowledgement**: within 48 hours.
- **Initial triage & severity assessment**: within 5 business days.
- **Patch & coordinated disclosure**: targeted within 14 days for confirmed guard bypasses or critical CVEs, with a regression test added to the bypass suite before release.
