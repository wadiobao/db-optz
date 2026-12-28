# Changelog

All notable changes to `sql-optz` are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased] / [0.2.0]

### Added
- **Programmatic Escape Hatch (`core` & `spring-boot-starter`)**:
  - Thread-scoped `SqlOptzBypass.suppressRules(...)` and `SqlOptzBypass.runUnchecked(...)` API with mandatory audit `reason`, nested scope restoration, `ENGINE_BYPASS` audit findings, and `sqloptz.bypass.total` metrics.
  - Optional Spring AOP `@SqlOptzBypass` annotation + `SqlOptzBypassAspect` (auto-configured when `spring-boot-starter-aop` is present).
- **Lock-Free Runtime Kill-Switch & Actuator Endpoint (`core` & `spring-boot-starter`)**:
  - `RuntimeControl` supporting live `enabled` kill-switch, `dryRun` toggle, and per-rule `Mode` overrides without restarting the JVM.
  - Spring Boot Actuator endpoint `/actuator/sqloptz` (`GET` to inspect state, `POST` to toggle `enabled`, `dryRun`, override a rule mode, or clear overrides).
- **Spring Boot 3 Ecosystem Compatibility (`spring-boot-starter`)**:
  - Automatic unwrapping of `SmartDataSourceProxy` for **Flyway** (`FlywayConfigurationCustomizer` + `@FlywayDataSource` skip) and **Liquibase** (`SpringLiquibase` + `@LiquibaseDataSource` skip).
  - Configurable `sql-optz.datasource.exclude-bean-names` and `sql-optz.datasource.unwrap-migrations`.
  - Configurable `sql-optz.parser.*` (`max-sql-length`, `parse-timeout`, `cache-max-weight`, `cache-expire-after-access`) for large Hibernate/JPA/jOOQ queries.
  - Verified compatibility tests with **HikariCP**, Flyway, Actuator, and Spring AOP.
- **Additional Micrometer Metrics**:
  - `sqloptz.parser.failures.total{status="failed|timeout|too_long"}`
  - `sqloptz.bypass.total{scope="all|rule|kill_switch"}`
- **Benchmarks & Production Documentation**:
  - Expanded JMH benchmarks (`AverageTime` + `SampleTime` p50/p95/p99) comparing `rawPreparedStatementBaseline`, `proxyPreparedStatementExecute`, `runtimeKillSwitchDisabled`, and `CacheMemoryEstimator`.
  - Added `docs/observability.md`, `docs/rollout-playbook.md`, `LICENSE`, `SECURITY.md`, `CONTRIBUTING.md`, and `CHANGELOG.md`.
  - Added all-in-one Docker Compose full-stack demo (PostgreSQL 16 + Spring Boot 3 + Next.js static export).

### Fixed
- Ordered `SqlOptzAutoConfiguration` after Spring Boot Actuator's `MetricsAutoConfiguration` so `MicrometerSqlOptzMetrics` reliably binds to `MeterRegistry` on startup.
- Normalized unanalysable `UnsupportedStatement` parse failure metrics to `status="failed"` instead of `status="ok"`.

## [0.1.1] - 2026-12-26

### Changed
- Upgraded `org.postgresql:postgresql` to `42.7.15` and Spring Boot to `3.5.16` to eliminate transitive CVEs.
- Upgraded `central-publishing-maven-plugin` to `0.12.0` for Maven Central publishing compatibility.
- Added README badges and real-world Spring Boot / JDBC / SafeSqlRewriter usage examples.

## [0.1.0] - 2026-12-25

### Added
- Initial Maven Central release of `sql-optz-core`, `sql-optz-jdbc-proxy`, and `sql-optz-spring-boot-starter`.
- PostgreSQL-dialect JSqlParser wrapper with bounded Caffeine summary cache and fail-closed `RuleEngine`.
- Guard rules: `GUARD_MULTI_STATEMENT`, `GUARD_READ_ONLY`, `GUARD_TABLE_COLUMN_ALLOWLIST`, `GUARD_WRITE_WITHOUT_WHERE`, `GUARD_LEDGER_APPEND_ONLY`.
- Lint rules: `LINT_SELECT_STAR`, `LINT_LEADING_WILDCARD`, `LINT_LARGE_OFFSET`, `LINT_FUNCTION_ON_INDEXED_COLUMN`, `LINT_PII_COLUMN_ACCESS`.
- `SchemaMetadata` + PostgreSQL `JdbcMetadataExtractor`, `ParamHints`, `SmartDataSourceProxy`, `AsyncExplainAnalyzer` (`EXPLAIN (FORMAT JSON)`), `SafeSqlRewriter`, `AuditLogListener`, and `MicrometerSqlOptzMetrics`.
