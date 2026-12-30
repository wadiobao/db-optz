<div align="center">

# db-optz

**Thư viện bảo vệ SQL theo nguyên tắc fail-closed, kiểm tra anti-pattern hiệu năng PostgreSQL, rewrite SQL có chứng minh an toàn và phân tích `EXPLAIN (FORMAT JSON)` bất đồng bộ cho Java 17+ & Spring Boot 3.**

[![CI](https://github.com/wadiobao/db-optz/actions/workflows/ci.yml/badge.svg)](https://github.com/wadiobao/db-optz/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.wadiobao/db-optz-spring-boot-starter?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.wadiobao/db-optz-spring-boot-starter)
[![Javadoc](https://img.shields.io/badge/Javadoc-GitHub%20Pages-0A66C2?logo=openjdk&logoColor=white)](https://wadiobao.github.io/db-optz/)
[![Java](https://img.shields.io/badge/Java-17%2B-ED8B00?logo=openjdk&logoColor=white)](https://adoptium.net/)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-15%20%7C%2016%20%7C%2017-4169E1?logo=postgresql&logoColor=white)](https://www.postgresql.org/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.x-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

[English](README.md) | **Tiếng Việt**

[Bắt đầu nhanh](#bắt-đầu-nhanh-2-phút) • [Domain Packs](#các-gói-luật-đa-domain-rule-packs) • [Kiến trúc & SPI](#kiến-trúc--độc-lập-spi) • [Benchmark](#hiệu-năng--bộ-nhớ) • [Danh sách Rule](docs/rules.md) • [Demo](#chạy-demo-full-stack)

</div>

---

## Tại sao chọn `db-optz`?

Phần lớn sự cố SQL nghiêm trọng lọt qua code review vì truy vấn do ORM tự sinh, kiểu dữ liệu thật của tham số `?`, cấu trúc chỉ mục trên PostgreSQL và vòng lặp N+1 chỉ xuất hiện **lúc chạy thật (runtime)**. `db-optz` bọc trực tiếp JDBC `DataSource` trong tiến trình với chi phí **~1.7 µs** và không thêm bước nhảy mạng:

- **Bảo vệ Fail-Closed trước khi chạm DB:** Chặn `DELETE`/`UPDATE` thiếu `WHERE` hoặc dùng hằng đúng (`1 = 1`, `NOT false`), multi-statement injection, hàm nguy hiểm (`pg_sleep`, `pg_read_file`) và SQL không phân tích được (`SO001`–`SO003`).
- **Trí tuệ hiệu năng độc quyền tầng JDBC:** Phát hiện ép kiểu ngầm làm hỏng B-Tree index (đối chiếu `ParamType` của `PreparedStatement` với catalog PostgreSQL), vi phạm cột dẫn đầu composite index, khóa ngoại thiếu index, `SELECT` không giới hạn, vòng lặp N+1, transaction mở quá lâu / `idle in transaction`, và 5 tín hiệu từ `EXPLAIN (FORMAT JSON)` (tuyệt đối không chạy `ANALYZE`).
- **Giám sát Zero-Literal & Kill-Switch tức thì:** Chỉ ghi mã băm SHA-256 (an toàn PCI-DSS/GDPR), xuất JSON audit cho SIEM (sự kiện thay đổi cấu hình và bypass không bao giờ bị tiết lưu log), cho phép tắt khẩn cấp hoặc hạ bậc từng luật trong < 1 giây qua `/actuator/dboptz` và `@DbOptzBypass` có kiểm toán.
- **Microkernel + Domain Rule Packs cắm-là-chạy:** Dễ dàng gắn thêm gói cho [Multi-Tenant SaaS](packs/saas/README.md), [AI / Text-to-SQL Sandbox](packs/ai-sandbox/README.md) và [Fintech](packs/fintech/README.md) — cấu hình qua YAML hoặc thẻ ngữ nghĩa PostgreSQL `COMMENT ON TABLE / COLUMN` (`@dboptz:*`).
- **Chặn lỗi ngay trên CI (Shift-Left):** Đánh đỏ Pull Request tự động khi test phát sinh N+1 hoặc ép kiểu ngầm với `@AssertDbOptzClean` (`db-optz-junit`).

```mermaid
flowchart LR
    App["Ứng dụng Spring Boot / JDBC"] --> Proxy["SmartDataSourceProxy\n(~1.7 µs hot path)"]
    Proxy --> Engine["RuleEngine (Fail-Closed Guards + Lints)\n+ Giám sát N+1 / Transaction theo Connection"]
    Engine -->|Chặn: SO001–SO003| Reject["SqlGuardViolationException\n(Chưa chạm DB)"]
    Engine -->|Hợp lệ| PG[("PostgreSQL 15–17")]
    Proxy -.->|Nền Bất đồng bộ| Meta["JdbcMetadataExtractor\n(pg_catalog + thẻ @dboptz:*)"]
    Proxy -.->|Phễu 5 cổng Backpressure| Explain["AsyncExplainAnalyzer\n(Chỉ EXPLAIN JSON, không ANALYZE)"]
```

---

## Bắt đầu nhanh (< 2 phút)

### 1. Thêm Spring Boot Starter

Đã phát hành trên **Maven Central** (không cần khai báo `<repositories>`):

**Maven**
```xml
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-spring-boot-starter</artifactId>
  <version>0.4.0</version>
</dependency>
```

**Gradle (Kotlin DSL)**
```kotlin
implementation("io.github.wadiobao:db-optz-spring-boot-starter:0.4.0")
```

### 2. Cấu hình tối thiểu trong `application.yml`

```yaml
db-optz:
  default-mode: SUGGEST          # OFF | OBSERVE | SUGGEST | ENFORCE
  rules:
    GUARD_MULTI_STATEMENT: ENFORCE
    GUARD_WRITE_WITHOUT_WHERE: ENFORCE
  explain:
    enabled: true                # Chỉ chạy EXPLAIN (FORMAT JSON) — không bao giờ dùng ANALYZE
    sample-rate: 0.1
```

Mọi `DataSource` bean (HikariCP, ...) được tự động bọc trong suốt, còn Flyway và Liquibase tự động được unwrap để migration lúc khởi động không bao giờ bị chặn oan.

<details>
<summary><strong>Xem đầy đủ cấu hình Spring Boot (tất cả tùy chọn)</strong></summary>

```yaml
db-optz:
  enabled: true
  default-mode: SUGGEST          # OFF | OBSERVE | SUGGEST | ENFORCE
  dry-run: false                 # Ghi log ENGINE_DRY_RUN thay vì ném ngoại lệ chặn
  read-only: false
  strict-semicolon: true
  rules:
    GUARD_MULTI_STATEMENT: ENFORCE
    GUARD_WRITE_WITHOUT_WHERE: ENFORCE
    GUARD_LONG_TRANSACTION: SUGGEST
  lint:
    large-offset: 1000
    unbounded-select-rows: 100000
    large-in-list: 100
  metadata:
    enabled: true
    cache-ttl: 5m
    warmup-tagged-tables: true   # Nạp gộp & ghim sẵn bảng @dboptz:* sau khi Flyway/Liquibase chạy xong
  explain:
    enabled: true
    max-concurrency: 2
    sample-rate: 0.1
    max-per-minute: 30
    dedupe-ttl: 10m
    min-rows-threshold: 1000
    statement-timeout: 500ms
  transaction:
    enabled: true
    n-plus-one-threshold: 10
    max-duration: 5s
    max-statements: 100
  packs:                         # Tự động phát hiện các gói RulePack (db-optz-pack-*)
    fintech:
      ledger-tables: [ledger_entries]
      pii-enabled: true
      pii-blocking: false
    saas:
      enabled: true
      tenant-column: tenant_id
      tenant-tables: [orders, invoices]
      exempt-tables: [plans, currencies]
    ai-sandbox:
      enabled: false
      max-rows: 500
      max-joins: 4
      forbid-cartesian-join: true
      forbid-recursive-cte: true
  audit:
    enabled: true
    min-severity: ERROR
  parser:
    max-sql-length: 100000
    parse-timeout: 2s
    cache-max-weight: 8000000
    cache-expire-after-access: 1h
  datasource:
    unwrap-for-migrations: true
    exclude-bean-names: [flywayDataSource, liquibaseDataSource]
```

</details>

---

## Các Gói luật Đa Domain (Rule Packs)

Các luật nghiệp vụ chuyên ngành được tách thành từng module độc lập (chỉ phụ thuộc duy nhất `db-optz-sql-core`), tự đăng ký qua `java.util.ServiceLoader` và cấu hình đồng nhất dưới `db-optz.packs.<id>.*` (kiểm tra fail-fast khi trùng mã gói hoặc sai cờ boolean, kèm log `WARN` lúc khởi động nếu luật `GUARD` chưa đặt chế độ `ENFORCE`):

| Gói Domain | Artifact | Luật cốt lõi | Tài liệu chi tiết |
|---|---|---|---|
| **Multi-Tenant SaaS** | `db-optz-pack-saas` | `GUARD_TENANT_ISOLATION` (kiểm tra từng thực thể bảng trong CTE/subquery/self-join/join), `GUARD_TENANT_INSERT_REQUIRED` | [packs/saas/README.md](packs/saas/README.md) |
| **AI / Text-to-SQL Sandbox** | `db-optz-pack-ai-sandbox` | `GUARD_AI_SANDBOX` (chỉ đọc + ép `LIMIT <= maxRows` tầng ngoài + chặn hàm DoS & system catalog), `GUARD_COMPLEXITY_BUDGET` | [packs/ai-sandbox/README.md](packs/ai-sandbox/README.md) |
| **Fintech & Banking** | `db-optz-pack-fintech` | `GUARD_LEDGER_APPEND_ONLY`, `GUARD_PII_COLUMN_ACCESS` / `LINT_PII_COLUMN_ACCESS` (gồm `TABLE`, `RETURNING *`, chiếu nguyên dòng) | [packs/fintech/README.md](packs/fintech/README.md) |

### Gắn thẻ Ngữ nghĩa trực tiếp trên PostgreSQL (`COMMENT ON TABLE / COLUMN`)

DBA chỉ cần gắn thẻ 1 lần trên PostgreSQL — mọi microservice gắn `db-optz` sẽ tự động áp đúng luật mà không cần lặp lại danh sách bảng ở từng file YAML (đọc từ `pg_description` với **0 round-trip bổ sung**):

```sql
COMMENT ON TABLE ledger_entries IS 'Sổ cái bất biến @dboptz:append-only';
COMMENT ON TABLE invoices       IS 'Hóa đơn khách hàng @dboptz:tenant-scoped(tenant_id)';
COMMENT ON TABLE plans          IS 'Danh mục dùng chung @dboptz:global';
COMMENT ON COLUMN users.ssn     IS 'Mã định danh cá nhân @dboptz:pii';
```

Bật `db-optz.metadata.warmup-tagged-tables: true` để tự động nạp trước toàn bộ bảng gắn thẻ **sau khi Flyway/Liquibase hoàn tất** bằng **1 kết nối + 4 câu truy vấn gộp** (tôn trọng đúng `search_path` của PostgreSQL). Mọi bảng mang thẻ `@dboptz:*` được **ghim vĩnh viễn trong RAM** để chính sách bảo mật không bao giờ hết hạn hay bị đẩy khỏi cache.

---

## Kiến trúc & Độc lập SPI

`db-optz` thiết kế theo kiến trúc **Two-Tier Polyglot Microkernel (Ports & Adapters)**. Toàn bộ thư viện ngoài (`JSqlParser`, `Caffeine`, `Micrometer`, `Spring`, JDBC driver từng hãng) được ẩn sau các interface JDK thuần và được kiểm tra tự động trong CI qua `KernelBoundaryTest`, `PublicApiBoundaryTest` và `JdbcProxyBoundaryTest`:

| Module | Vai trò |
|---|---|
| `db-optz-kernel` | Lõi quản trị 100% JDK thuần không phụ thuộc loại DB (`Mode`, `Severity`, `Finding`, `GuardViolation`, `RuntimeControl`, `OptzBypass`, `Fingerprints`, `FindingPublisher`, `AuditLogListener`, `SemanticTagParser`, `OptzCache` SPI — 0 `java.sql.*`, 0 `jsqlparser`, 0 Spring/Micrometer) |
| `db-optz-sql-core` | Cổng phân tích cú pháp SQL (`SqlStatementParser`, `SqlParserBackend`), `SqlDialect` SPI (`GenericSqlDialect`), `RuleEngine` fail-closed, bộ luật SQL phổ quát và `SafeSqlRewriter` |
| `db-optz-jdbc-proxy` | `SmartDataSourceProxy`, `JdbcMetadataExtractor` bất đồng bộ SWR (`MetadataDialect` SPI), `ConnectionTransactionTracker`, và `AsyncExplainAnalyzer` 5 cổng điều áp (`ExplainDialect` SPI) |
| `db-optz-dialect-postgres` | Provider PostgreSQL cho `SqlDialect`, `MetadataDialect` (`pg_catalog` + nạp trước `@dboptz:*` / `@sqloptz:*`), và `ExplainDialect` (`EXPLAIN (FORMAT JSON)` & PG 16+ `GENERIC_PLAN`), tự đăng ký qua `META-INF/services/` |
| `db-optz-mongo` | Adapter NoSQL bản địa cho MongoDB chỉ phụ thuộc `db-optz-kernel` (`SmartMongoClientProxy`, bộ phân tích BSON zero-literal, chống IDOR với `OptzTenantContext`, AI Sandbox, N+1, và 5-gate async `QUERY_PLANNER` `COLLSCAN` — [nosql/mongo/README.md](nosql/mongo/README.md)) |
| `db-optz-micrometer` | Adapter Micrometer dùng chung cho mọi DB (`MicrometerOptzMetrics`), chỉ phụ thuộc `db-optz-kernel` |
| `db-optz-pack-*` | Các gói luật domain (`fintech`, `saas`, `ai-sandbox`) chỉ phụ thuộc duy nhất `db-optz-sql-core` |
| `db-optz-spring-boot-starter` | Auto-config Spring Boot 3 tách lớp (`DbOptzKernelAutoConfiguration` + `DbOptzSqlAutoConfiguration` + `DbOptzMongoAutoConfiguration` tùy chọn), tự phát hiện `RulePack`, `/actuator/dboptz` hợp nhất, AOP `@DbOptzBypass`, tự unwrap Flyway/Liquibase |
| `db-optz-junit` | JUnit 5 Extension (`@AssertDbOptzClean`) đánh đỏ CI sớm, chỉ phụ thuộc `db-optz-kernel` |

**Các cổng mở rộng SPI (không cần sửa code lõi):**
- **Thêm SQL Dialect (`SqlDialect`, `MetadataDialect`, `ExplainDialect`):** Cắm thêm JAR dialect qua `META-INF/services` hoặc chọn qua `db-optz.dialect`.
- **Thay SQL Parser (`SqlParserBackend`):** Khai báo `@Bean SqlParserBackend` hoặc `META-INF/services` để cắm `libpg_query` (JNI/FFM).
- **Thay Cache (`OptzCacheFactory`):** Khai báo `@Bean OptzCacheFactory` để thay adapter Caffeine mặc định.
- **Thay Telemetry (`EvaluationMetrics`, `ExplainMetrics`, `GuardListener`):** Tự triển khai cho OpenTelemetry hoặc hệ thống SIEM nội bộ.

---

## Ví dụ sử dụng cốt lõi

### Bắt lỗi truy vấn bị chặn tập trung (`@RestControllerAdvice`)

```java
@RestControllerAdvice
public class SqlGuardExceptionHandler {

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<Map<String, Object>> handleSqlGuard(DataAccessException ex) {
        if (ex.getRootCause() instanceof SqlGuardViolationException v) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "code", v.getSQLState(),         // SO001 | SO002 | SO003
                    "rule", v.getRuleId(),
                    "statementId", v.getStatementId(), // mã băm SHA-256 an toàn, không lộ SQL
                    "message", v.getMessage()
            ));
        }
        throw ex;
    }
}
```

### Cổng thoát có kiểm toán (Escape Hatch) & Kill-Switch thời gian thực

`db-optz` chủ động **không hỗ trợ** comment hint (`/* db-optz:ignore */`) để tránh kẻ tấn công tự chèn chỉ thị tắt tường lửa. Hãy dùng scope Java/Spring hoặc Actuator:

```java
// Phạm vi hẹp theo luồng (luôn ghi ENGINE_BYPASS sang SIEM)
OptzBypass.suppressRules(
        Set.of("GUARD_WRITE_WITHOUT_WHERE"),
        "JIRA-1420: dọn bảng tạm ban đêm",
        () -> jdbcTemplate.update("DELETE FROM staging_import_buffer")
);

// Hoặc annotation Spring AOP (cần spring-boot-starter-aop)
@DbOptzBypass(rules = {"GUARD_WRITE_WITHOUT_WHERE"}, reason = "JIRA-1420: dọn bảng tạm")
public void purgeStagingBuffer() {
    jdbcTemplate.update("DELETE FROM staging_import_buffer");
}
```

```bash
# Xem trạng thái sống & thống kê cache
curl -s http://localhost:8080/actuator/dboptz

# Tắt khẩn cấp toàn cục hoặc hạ bậc 1 luật (không cần restart, luôn ghi audit SIEM)
curl -X POST http://localhost:8080/actuator/dboptz -H "Content-Type: application/json" -d '{"enabled": false}'
curl -X POST http://localhost:8080/actuator/dboptz -H "Content-Type: application/json" -d '{"ruleId": "GUARD_WRITE_WITHOUT_WHERE", "mode": "OBSERVE"}'
```

> [!WARNING]
> **Bảo mật — Bắt buộc khóa chặt `/actuator/dboptz` trên production:** Bất kỳ ai gọi được `POST /actuator/dboptz` đều có thể tắt toàn bộ lớp bảo vệ database (`{"enabled": false}`) hoặc hạ bậc luật về `OBSERVE`. Tuyệt đối không mở endpoint này ra Internet công khai: hãy khóa bằng **Spring Security** (chỉ cho role quản trị/SRE qua `EndpointRequest.to("dboptz")`) và/hoặc cô lập Actuator trên cổng management nội bộ (`management.server.port=8081`, `management.server.address=127.0.0.1`).

### Cổng chất lượng trên CI (`db-optz-junit`)

```java
@SpringBootTest(properties = "db-optz.testing.record-findings=true")
class OrderServiceIT {

    @Test
    @AssertDbOptzClean(failOnRules = {"LINT_SELECT_STAR"})
    void listOrdersHasNoNPlusOneOrImplicitCasts() {
        orderService.listRecentOrders(42L);
    }
}
```

<details>
<summary><strong>Xem thêm: Tích hợp Java / JDBC thuần &amp; SafeSqlRewriter</strong></summary>

#### Java / JDBC thuần (không dùng Spring Boot)

```java
DataSource rawDs = createHikariDataSource();

SqlStatementParser parser = CachingSqlParser.create(ParserConfig.defaults());
JdbcMetadataExtractor metadata = JdbcMetadataExtractor.nonBlocking(rawDs, Duration.ofMinutes(5), 1_000L);
metadata.warmUpTaggedTables();

RuleEngine engine = new RuleEngine(
        parser,
        new RuleRegistry(RulePresets.allRecommended()),
        new ModeResolver(Mode.SUGGEST, Map.of(
                "GUARD_MULTI_STATEMENT", Mode.ENFORCE,
                "GUARD_WRITE_WITHOUT_WHERE", Mode.ENFORCE
        )),
        Clock.systemUTC(),
        false,
        metadata
);

FindingPublisher publisher = new FindingPublisher(
        Severity.INFO, Duration.ofMinutes(1), List.of(new AuditLogListener(Severity.ERROR)));

DataSource guardedDs = new SmartDataSourceProxy(rawDs, engine, publisher);
```

#### Rewrite SQL an toàn (`SafeSqlRewriter`)

Kiểm chứng vi sai trên PostgreSQL thật (`DifferentialRewriteIT`):
- Mở rộng `SELECT *` / `alias.*` đúng thứ tự `attnum` khi biết đầy đủ `SchemaMetadata`.
- Chuyển `NOT IN` -> `NOT EXISTS` chỉ khi cả 2 vế đều `NOT NULL` và không có `OUTER JOIN`.
- Gom chuỗi `col = v1 OR col = v2 ...` thành `col IN (v1, v2, ...)`.
- Xóa `ORDER BY` thừa trong subquery (giữ nguyên khi có `LIMIT`/`OFFSET`, `DISTINCT`, `FOR UPDATE`, tham số `?`, hoặc `string_agg`/`array_agg`).

```java
SafeSqlRewriter rewriter = new SafeSqlRewriter();
RewriteResult result = rewriter.rewrite(
        "SELECT id FROM users WHERE id NOT IN (SELECT user_id FROM orders)",
        metadata,
        RewriteOptions.allSafe());
```

</details>

---

## Hiệu năng & Bộ nhớ

Đo bằng **JMH 1.37** trên **JDK 17.0.12 (HotSpot 64-Bit)** với câu truy vấn PostgreSQL `JOIN` 2 bảng (cache tóm tắt đã ấm):

| Benchmark | Trung bình | p50 | p95 | p99 | Phạm vi đo |
|---|---|---|---|---|---|
| `rawPreparedStatementBaseline` | `0.004 µs` | `<0.10 µs` | `0.10 µs` | `0.10 µs` | JDBC thuần làm chuẩn |
| `parseCacheHit` | `0.064 µs` | `0.10 µs` | `0.20 µs` | `1.10 µs` | Tra cứu bộ đệm tóm tắt |
| `runtimeKillSwitchDisabled` | `0.213 µs` | `0.20 µs` | `0.40 µs` | `0.50 µs` | Đi thẳng khi tắt kill-switch |
| `evaluateFullRulePackCached` | `1.17 µs` | `1.10 µs` | `2.60 µs` | `3.10 µs` | Đánh giá trọn bộ luật trên cache |
| `proxyPreparedStatementExecute` | `1.69 µs` | `1.50 µs` | `3.40 µs` | `3.70 µs` | Toàn trình JDBC Proxy + `ParamHints` + luật |
| `parseCacheMiss` | `392.5 µs` | `354.3 µs` | `547.8 µs` | `1,028.6 µs` | Parse lần đầu (1 lần duy nhất cho mỗi mẫu SQL) |

**Dung lượng Heap Cache (`CacheMemoryEstimator` — hủy ngay cây AST sau 1 lượt duyệt):**
- `1.000` mẫu SQL khác nhau: **1.32 MB** (~1.39 KB/mẫu)
- `10.000` mẫu SQL khác nhau: **12.36 MB** (~1.30 KB/mẫu)

---

## Tổng quan Bộ Luật

Xem chi tiết từng luật, mức độ và cấu hình tại [docs/rules.md](docs/rules.md).

| Nhóm | Danh sách Luật |
|---|---|
| **Core Guards (`GUARD`)** | `GUARD_MULTI_STATEMENT`, `GUARD_READ_ONLY`, `GUARD_TABLE_COLUMN_ALLOWLIST`, `GUARD_WRITE_WITHOUT_WHERE` |
| **Core Lints (`LINT`)** | `LINT_SELECT_STAR`, `LINT_LEADING_WILDCARD`, `LINT_LARGE_OFFSET`, `LINT_FUNCTION_ON_INDEXED_COLUMN`, `LINT_IMPLICIT_TYPE_CAST`, `LINT_INDEX_LEFTMOST_PREFIX`, `LINT_UNBOUNDED_SELECT`, `LINT_UNINDEXED_FOREIGN_KEY`, `LINT_LARGE_IN_LIST` |
| **JDBC Lifecycle** | `LINT_N_PLUS_ONE`, `GUARD_LONG_TRANSACTION` |
| **Async EXPLAIN** | `EXPLAIN_SEQ_SCAN`, `EXPLAIN_HIGH_COST_SORT`, `EXPLAIN_NESTED_LOOP_HIGH_ROWS`, `EXPLAIN_INEFFICIENT_INDEX_FILTER`, `EXPLAIN_STALE_STATS` |
| **Domain Packs** | [Fintech](packs/fintech/README.md) (`GUARD_LEDGER_APPEND_ONLY`, `PII`), [SaaS](packs/saas/README.md) (`GUARD_TENANT_ISOLATION`, `GUARD_TENANT_INSERT_REQUIRED`), [AI Sandbox](packs/ai-sandbox/README.md) (`GUARD_AI_SANDBOX`, `GUARD_COMPLEXITY_BUDGET`) |

---

## Chạy Demo Full-Stack

Khởi chạy trọn bộ PostgreSQL 16 + Backend Spring Boot 3 + Giao diện Next.js chỉ bằng 1 lệnh:

```bash
cd demo
docker compose up --build
```

- **Dashboard:** http://localhost:3000 (kịch bản Guard/Lint/EXPLAIN một chạm, SQL Playground, xem trước `SafeSqlRewriter`, luồng Findings & SIEM JSON trực tiếp)
- **Backend API:** http://localhost:8080

---

## Build & Kiểm thử

Yêu cầu **Java 17+**:

```bash
./mvnw -B test        # Unit test, property-based & kiểm tra biên Public API (không cần Docker)
./mvnw -B verify      # Đầy đủ cả Testcontainers PostgreSQL & DifferentialRewriteIT
./mvnw -B -Pbenchmark -pl benchmarks -am -DskipTests package && java -jar benchmarks/target/benchmarks.jar
```

## Tài liệu & Quản trị mã nguồn mở

- [Danh sách Rule](docs/rules.md) • [Ranh giới bảo mật](docs/limitations.md)
- [Observability, Metrics & Cảnh báo](docs/observability.md) • [Playbook triển khai Production](docs/rollout-playbook.md)
- [Changelog](CHANGELOG.md) • [Chính sách bảo mật](SECURITY.md) • [Hướng dẫn đóng góp](CONTRIBUTING.md) • [Giấy phép Apache-2.0](LICENSE)
