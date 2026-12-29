# Contributing to `db-optz`

Contributions are welcome — especially new PostgreSQL lint/guard rules, parser edge-case regression tests, Spring Boot ecosystem compatibility improvements, and documentation.

## Prerequisites

- **Java 17+** (tested on JDK 17 and JDK 21)
- **Docker** (required only for PostgreSQL Testcontainers integration & differential tests via `./mvnw verify`)

## Building and Running Tests

```bash
# Fast unit and property-based tests (no Docker required)
./mvnw -B test

# Full verification suite (includes PostgreSQL 15/16/17 Testcontainers & SafeSqlRewriter differential tests)
./mvnw -B verify

# PIT mutation testing on kernel, sql-core rules, engine, and rewriter
./mvnw -B -Pmutation -pl kernel,sql-core test-compile org.pitest:pitest-maven:mutationCoverage

# JMH microbenchmarks (avgt + sample p50/p95/p99)
./mvnw -B -Pbenchmark -pl benchmarks -am -DskipTests package
java -jar benchmarks/target/benchmarks.jar
```

## Architecture Principles

1. **Fail-closed security invariants**: Any new `RuleCategory.GUARD` rule must treat ambiguous or unparseable syntax as unsafe. Never log raw SQL text or parameter literals in findings, exceptions, or metrics.
2. **Literal-free telemetry**: All messages, exceptions, and `AuditLogListener` JSON outputs must identify statements strictly via `Fingerprints.hash(...)` (`statementId`), never raw SQL strings.
3. **Zero heavy transitive dependencies in `kernel` and `sql-core`**: Keep `db-optz-kernel` pure JDK + Caffeine + SLF4J (zero `java.sql.*`, zero `jsqlparser`), and `db-optz-sql-core` minimal (`db-optz-kernel` + JSqlParser + SLF4J). Optional integrations (`micrometer-core`, `spring-boot-actuator`, `spring-boot-starter-aop`, `flyway-core`) must stay `<optional>true</optional>`.
4. **Javadoc on public APIs**: Document exported classes, methods, and `@since` versions clearly; explain *why* non-obvious parser/security decisions exist.

## Pull Request Checklist

- [ ] Atomic, well-scoped commits with clear descriptions.
- [ ] Unit tests covering both positive detections and negative/edge cases (plus bypass tests for any `GUARD` rule).
- [ ] `./mvnw -B test` passes locally with zero warnings/errors.
- [ ] Documentation updated (`docs/rules.md`, `docs/observability.md`, `README.md`, `CHANGELOG.md`) when adding public APIs, rules, metrics, or properties.
