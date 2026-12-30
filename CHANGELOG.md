# Changelog

All notable changes to `db-optz` (formerly `sql-optz`) are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased] / [0.5.0-SNAPSHOT] — Polyglot Architecture (PostgreSQL + MongoDB) & Runtime Anti-IDOR

### Added
- **Runtime Cross-DB Anti-IDOR (`OptzTenantContext` in `db-optz-kernel`, `sql-core`, `jdbc-proxy`, `packs/saas`, `nosql/mongo`)**:
  - Added nestable LIFO `ThreadLocal` `OptzTenantContext.open(tenantId)` with precomputed SHA-256 hashes for zero-literal in-place tenant verification across both PostgreSQL/JDBC (SQL literals via `BoundColumnValues`, `?` params, `= ANY(?)` arrays, and `addBatch()` fast-path gating) and MongoDB BSON filters/inserts/updates.
  - Added directed `LEFT JOIN` tenant equivalence propagation (`left → right` only) in `packs/saas`.
- **Two-Axis Plugin Architecture (Pure-Kernel Starter + Opt-in DB Plugins + Polyglot Domain Packs)**:
  - Made `db-optz-spring-boot-starter` a **100% pure-kernel starter** (`db-optz-kernel` + `db-optz-micrometer` + `spring-boot-autoconfigure` only; marked `db-optz-jdbc-proxy`, `db-optz-dialect-postgres`, and `db-optz-mongo` as `<optional>true</optional>`). Removed all SQL/JDBC imports from `DbOptzProperties`, `DbOptzActuatorEndpoint`, and `DbOptzKernelAutoConfiguration` (extracted `SqlPropertiesMapper`, tightened `DbOptzSqlAutoConfiguration` `@ConditionalOnClass`, verified by `StarterPluginBoundaryTest` with Reflection & `HidingClassLoader`).
  - Introduced `MongoRulePack` + `MongoRulePackLoader` SPI (`ServiceLoader`) in `db-optz-mongo`, keeping 8 universal core MongoDB rules in `db-optz-mongo` and moving MongoDB Multi-Tenant Anti-IDOR (`SaasMongoRulePack`) into `db-optz-pack-saas` and MongoDB AI Sandbox (`AiSandboxMongoRulePack`) into `db-optz-pack-ai-sandbox` (both packs declare `<optional>true</optional>` on `db-optz-sql-core` & `db-optz-mongo` so adding a pack never pulls an unused database engine, and startup fails fast if enabled in YAML without the pack JAR).
- **Native NoSQL MongoDB Adapter (`nosql/mongo` — `db-optz-mongo`)**:
  - Pure-JDK `db-optz-kernel` integration (zero `java.sql.*`, zero JSqlParser, zero Spring dependencies) with fail-closed 5-tier driver proxy (`MongoClient`/`MongoCluster` → `MongoDatabase` → `MongoCollection` → lazy `FindIterable`/`AggregateIterable`/`DistinctIterable`/`MappedIterable`), transitive `with*()` & `map()` re-wrapping, `ClientSession` offset handling, and idempotent Spring Data `MongoDatabaseFactory` wrapping.
  - Pre-codec depth (`32`) and visited-node (`2,048`) DoS guard against exponential DAG blowups (`ParseStatus.TOO_COMPLEX`), zero-literal canonical `BsonShapeFingerprinter` (zero-alloc 0/1/2-key fast path), and 8 core universal MongoDB rules (`MONGO_GUARD_EMPTY_FILTER_WRITE`, `MONGO_GUARD_NO_SERVER_JS`, `MONGO_GUARD_READ_ONLY`, `MONGO_LINT_UNANCHORED_REGEX`, `MONGO_LINT_LARGE_SKIP`, `MONGO_LINT_N_PLUS_ONE`, `MONGO_LINT_COLLSCAN`, `MONGO_LINT_IN_MEMORY_SORT`) plus `MongoRulePack` SPI for `MONGO_GUARD_TENANT_ISOLATION`, `MONGO_GUARD_TENANT_INSERT_REQUIRED`, and `MONGO_GUARD_AI_SANDBOX`.
  - Identity-weakref `MongoOperationTracker` (`WeakReference` + `ReferenceQueue` + `ConcurrentHashMap`) and 5-gate async `QUERY_PLANNER` explain analyzer (`Semaphore` before `RateLimit`, lazy `Supplier` snapshot, `core=max` + `allowCoreThreadTimeOut`) decoding Classic, SBE, Sharded, and Aggregation plans.
- **Unified Control Plane Security (`OptzRuleContributor` & `db-optz.actuator.allow-write`)**:
  - Added `OptzRuleContributor` SPI so SQL and MongoDB rules register uniformly with startup validation and `/actuator/dboptz`.
  - Mutating `POST /actuator/dboptz` calls now require explicit opt-in (`db-optz.actuator.allow-write: true`, default `false`).
- **Polyglot Interactive Demo (`demo/`)**:
  - Upgraded workbench to 20 live scenarios across PostgreSQL 16 (Hibernate, Spring Data JPA, Native SQL, Raw JDBC) and MongoDB 7/8 with 1-click quick tours, inline rule mode & `Dry-Run` controls, Before/After impact comparison, live `OptzTenantContext` switcher, and host-DB-first Docker Compose (`DemoDataBootstrap` idempotent auto-seed + optional `docker-compose.local-db.yml`).

### Changed (Breaking — Pre-1.0 Architectural Foundation)
- **Umbrella Rebrand (`sql-optz` → `db-optz`)**:
  - Artifacts: `db-optz-parent`, `db-optz-kernel`, `db-optz-sql-core`, `db-optz-jdbc-proxy`, `db-optz-dialect-postgres`, `db-optz-micrometer`, `db-optz-junit`, `db-optz-pack-{fintech,saas,ai-sandbox}`, `db-optz-spring-boot-starter`.
  - Non-overlapping Java package roots across every module (zero JPMS split packages): `io.github.wadiobao.dboptz.{kernel,sql,jdbc,dialect.postgres,metrics,junit,pack.*,spring,testkit,bench,demo}.*`.
  - Spring Boot YAML prefix: `db-optz.*` (with new `db-optz.dialect: auto|postgresql|generic`), Actuator endpoint `/actuator/dboptz`, AOP bypass `@DbOptzBypass`, JUnit 5 `@AssertDbOptzClean`, Micrometer metrics `dboptz.*`, SIEM JSON `"event":"DB_GUARD_AUDIT"` with `"engine"` field.
  - Semantic tag parser supports `@dboptz:*` as primary syntax while maintaining full backward compatibility with `@sqloptz:*` comments.
- **Two-Tier Polyglot Kernel Extraction**:
  - Extracted **`db-optz-kernel`** — a pure-JDK database-agnostic governance core (zero `java.sql.*`, zero `jsqlparser`, zero Spring/Micrometer), verified in CI by `KernelBoundaryTest`.
  - Re-wired **`db-optz-micrometer`** and **`db-optz-junit`** to depend exclusively on `db-optz-kernel` (zero SQL dependency).
  - Split Spring Boot auto-configuration into `DbOptzKernelAutoConfiguration` (always active) and `DbOptzSqlAutoConfiguration` (`@ConditionalOnClass(DataSource.class)`).
- **SQL Dialect SPI Separation (`sql-core`, `jdbc-proxy`, `dialects/postgres`)**:
  - Renamed `core/` → `sql-core/` (`db-optz-sql-core`) and introduced `SqlDialect` + `SqlDialectLoader` + `GenericSqlDialect` SPI.
  - Introduced `MetadataDialect` + `ExplainDialect` SPIs in `db-optz-jdbc-proxy`, making `JdbcMetadataExtractor` (SWR cache + pinned tag store) and `AsyncExplainAnalyzer` (5-gate backpressure funnel + 5 plan analyzers) 100% vendor-agnostic.
  - Extracted PostgreSQL implementation (`PostgresDialect`, `PostgresMetadataDialect`, `PostgresExplainDialect`, `PostgresExplainJsonParser`) into **`dialects/postgres/` (`db-optz-dialect-postgres`)** registered via `META-INF/services/`.
- **Removed v0.4.0 Deprecated Items**:
  - Removed deprecated `internal.parse.SqlParser`, `internal.parse.ParserConfig`, and legacy `sql-optz.fintech.*` property bridge.

## [0.4.0]

### Added
- **Architectural Independence & Pure-JDK SPIs (`core`, `jdbc-proxy`, `spring-boot-starter`)**:
  - Sealed Public API boundaries so no third-party types (`JSqlParser`, `Caffeine`, `Micrometer`, `Spring`, `PostgreSQL`) or `internal.*` packages leak across public signatures — enforced automatically in CI by `PublicApiBoundaryTest` and `JdbcProxyBoundaryTest`.
  - Added Cache SPI (`SqlOptzCache`, `SqlOptzCacheFactory`, `CacheStatsSnapshot`) with `CaffeineSqlOptzCache` as the single internal Caffeine adapter.
  - Added Parser Port & Backend SPI (`api.parse.ParserConfig`, `SqlStatementParser`, `SqlParserBackend`, `CachingSqlParser` with `ServiceLoader` discovery + `JSqlParserBackend`), enabling future `libpg_query` (JNI/FFM) backends without modifying `RuleEngine` or rules.
  - Extracted `MicrometerSqlOptzMetrics` out of `sql-optz-core` into standalone module `sql-optz-micrometer` (`core` now has only 3 runtime dependencies: `jsqlparser`, `caffeine`, `slf4j-api`).
- **AST Scope/Complexity Enrichment & PostgreSQL Semantic Tagging (`core`, `jdbc-proxy`)**:
  - Added single-pass `QueryScopeInfo` (per-query-block tables, conjunctive `AND` equality/filter predicates, `INNER JOIN` propagation, self-comparison tautology rejection, explicit `INSERT` target columns) and `QueryComplexity` (`maxLimit`, `hasParameterizedLimit`, `joinCount`, `hasCartesianJoin`, `maxSubqueryDepth`, `cteCount`, `hasRecursiveCte`, `hasRowLock`, `hasNowaitOrSkipLocked`) to `StatementInfo`.
  - Added linear ReDoS-free `SemanticTagParser` (`@sqloptz:<tag>` / `@sqloptz:<tag>(<arg>)`) and semantic tag maps on `TableMetadata` and `ColumnMetadata`.
  - Extended `JdbcMetadataExtractor` to read `pg_catalog.obj_description` and `pg_catalog.col_description` with zero extra catalog round-trips, plus `warmUpTaggedTables()` (`sql-optz.metadata.warmup-tagged-tables=true`) to eliminate cold-start fail-open races for tag-driven security guards.
- **Pluggable Domain Rule Pack SPI & Wave 1 Packs (`packs/*`, `spring-boot-starter`)**:
  - Added `RulePack`, `RulePackConfig`, and `RulePackLoader` (`ServiceLoader`) plus unified `sql-optz.packs.<id>.*` auto-discovery in `SqlOptzAutoConfiguration` (with automatic backward-compatible bridge for legacy `sql-optz.fintech.*` properties) and unconditional SIEM forwarding for `AUDIT_*` rules in `AuditLogListener`.
  - **`sql-optz-pack-fintech`**: extracted `LedgerAppendOnlyRule` (now supporting `@sqloptz:append-only`) and `PiiColumnAccessRule` (now supporting `@sqloptz:pii`) into a dedicated pack module.
  - **`sql-optz-pack-saas`**: new Multi-Tenant SaaS isolation pack (`GUARD_TENANT_ISOLATION` across every CTE/subquery/join scope with `@sqloptz:tenant-scoped` / `@sqloptz:global`, and `GUARD_TENANT_INSERT_REQUIRED`).
  - **`sql-optz-pack-ai-sandbox`**: new AI / Text-to-SQL Sandbox pack (`GUARD_AI_SANDBOX` strict read-only + mandatory bounded `LIMIT` + system-catalog blocking, and `GUARD_COMPLEXITY_BUDGET` capping JOINs, subquery depth, CTEs, Cartesian joins, and `WITH RECURSIVE`).

### Changed / Migration Notes
- `LedgerAppendOnlyRule` and `PiiColumnAccessRule` moved from `sql-optz-core` to `io.github.wadiobao:sql-optz-pack-fintech` (package names preserved; add `sql-optz-pack-fintech` if using Fintech rules).
- `MicrometerSqlOptzMetrics` moved from `sql-optz-core` to `io.github.wadiobao:sql-optz-micrometer` (automatically pulled by `sql-optz-spring-boot-starter`; plain Java users add `sql-optz-micrometer` directly).
- `SqlParser.cacheStats()` and `JdbcMetadataExtractor.cacheStats()` now return `CacheStatsSnapshot` instead of Caffeine's `CacheStats` (same method names: `hitCount()`, `missCount()`, `loadCount()`, `evictionCount()`, `hitRate()`).
- Prefer `io.github.wadiobao.sqloptz.api.parse.ParserConfig`, `SqlStatementParser`, and `CachingSqlParser` over `internal.parse.ParserConfig` (deprecated) and `internal.parse.SqlParser`.

## [0.3.0]

### Added
- **JDBC-Exclusive Runtime Intelligence (`core` & `jdbc-proxy`)**:
  - `LINT_IMPLICIT_TYPE_CAST`: cross-references PostgreSQL column types in `SchemaMetadata` with bound `PreparedStatement` `ParamType` hints (`ParamHints`) and SQL literals to flag index-breaking implicit casts without storing literals.
  - `LINT_N_PLUS_ONE` & `GUARD_LONG_TRANSACTION`: per-connection `ConnectionTransactionTracker` detecting repeated identical `SELECT` loops (ignoring `addBatch()`) and long or `idle in transaction` sessions with zero cross-request pool bleed.
- **Deep PostgreSQL Index & Query Lint Rules (`core` & `jdbc-proxy`)**:
  - `LINT_INDEX_LEFTMOST_PREFIX`, `LINT_UNBOUNDED_SELECT` (using `pg_class.reltuples` with PK/unique point-lookup exemption), `LINT_UNINDEXED_FOREIGN_KEY` (incoming + outgoing FKs via `pg_constraint` with `CREATE INDEX CONCURRENTLY` suggestions), `LINT_LARGE_IN_LIST` (recommending `= ANY(?)`), and upgraded keyset pagination suggestions in `LINT_LARGE_OFFSET`.
- **Full `AsyncExplainAnalyzer` Plan Intelligence (`core` & `jdbc-proxy`)**:
  - Expanded `PlanNode` and `ExplainPlanJsonParser` (`Sort Key`, `Filter`, `Index Cond`, `Index Name`, `Join Type`, `Startup Cost`, `Plan Width`) and added 4 new planner-only signals: `EXPLAIN_HIGH_COST_SORT`, `EXPLAIN_NESTED_LOOP_HIGH_ROWS`, `EXPLAIN_INEFFICIENT_INDEX_FILTER`, and `EXPLAIN_STALE_STATS` (using `pg_stat_user_tables`).
- **`SafeSqlRewriter` Expansion & Shift-Left CI (`core` & `sql-optz-junit`)**:
  - Added `OR_CHAIN_TO_IN` and `REDUNDANT_SUBQUERY_ORDER_BY` provably-safe rewrites verified by `DifferentialRewriteIT`.
  - Added publishable `sql-optz-junit` module (`@AssertSqlOptzClean`, `SqlOptzCleanExtension`) and `SqlOptzFindingRecorder` to fail CI builds on disallowed `GUARD_*`, `LINT_*`, or `LINT_N_PLUS_ONE` findings.

## [0.2.0]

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
