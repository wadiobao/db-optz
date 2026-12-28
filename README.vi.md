[![CI](https://github.com/wadiobao/sql-optz/actions/workflows/ci.yml/badge.svg)](https://github.com/wadiobao/sql-optz/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.wadiobao/sql-optz-spring-boot-starter?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.wadiobao/sql-optz-spring-boot-starter)
[![Java](https://img.shields.io/badge/Java-17%2B-ED8B00?logo=openjdk&logoColor=white)](https://adoptium.net/)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-15%20%7C%2016%20%7C%2017-4169E1?logo=postgresql&logoColor=white)](https://www.postgresql.org/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.x-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://www.apache.org/licenses/LICENSE-2.0)

[English](README.md) | **Tiếng Việt**

# sql-optz

Thư viện bảo vệ SQL theo nguyên tắc **fail-closed**, kiểm tra anti-pattern hiệu năng PostgreSQL, rewrite SQL có chứng minh an toàn và phân tích `EXPLAIN (FORMAT JSON)` bất đồng bộ cho Java 17+ và Spring Boot 3.

## Kiến trúc các Module

| Module | Vai trò |
|---|---|
| `core` | Microkernel: Public API & SPI 100% JDK thuần (`SqlStatementParser`, `SqlParserBackend`, `SqlOptzCache`, `RulePack`, `SchemaMetadata`, `SemanticTagParser`), `RuleEngine` fail-closed, bộ luật phổ quát, `SafeSqlRewriter`, `AuditLogListener` (chỉ còn 3 dependency runtime: `jsqlparser`, `caffeine`, `slf4j-api`) |
| `micrometer` | Adapter Micrometer tách riêng (`MicrometerSqlOptzMetrics`) khỏi `core` để dễ mở rộng sang OpenTelemetry hoặc hệ thống giám sát khác |
| `jdbc-proxy` | `SmartDataSourceProxy` (`Connection` / `Statement` / `PreparedStatement` / `CallableStatement` / batch), `JdbcMetadataExtractor` bất đồng bộ (đọc thẻ ngữ nghĩa `pg_description` + warm-up lúc khởi động), và `AsyncExplainAnalyzer` |
| `packs/fintech` | Gói luật Fintech cắm-là-chạy (`sql-optz-pack-fintech`): `GUARD_LEDGER_APPEND_ONLY` (`@sqloptz:append-only`) và bảo vệ cột PII (`@sqloptz:pii`) |
| `packs/saas` | Gói luật Multi-Tenant SaaS (`sql-optz-pack-saas`): `GUARD_TENANT_ISOLATION` theo từng scope CTE/subquery/join (`@sqloptz:tenant-scoped`) và `GUARD_TENANT_INSERT_REQUIRED` |
| `packs/ai-sandbox` | Gói luật AI / Text-to-SQL Sandbox (`sql-optz-pack-ai-sandbox`): `GUARD_AI_SANDBOX` (chỉ đọc + ép `LIMIT <= maxRows` + chặn catalog/hàm nguy hiểm) và `GUARD_COMPLEXITY_BUDGET` |
| `spring-boot-starter` | Tự động cấu hình Spring Boot 3 qua `SqlOptzDataSourceBeanPostProcessor`, tự phát hiện `RulePack` dưới `sql-optz.packs.*`, `/actuator/sqloptz`, AOP `@SqlOptzBypass`, và tự động unwrap Flyway/Liquibase |
| `junit` | JUnit 5 Extension (`@AssertSqlOptzClean`) đánh đỏ CI khi test phát sinh `GUARD_*`, `LINT_*`, `LINT_N_PLUS_ONE` hoặc `EXPLAIN_*` |
| `testkit` | `PostgresFixture` dùng chung với Testcontainers cho integration & differential tests *(không phát hành)* |
| `benchmarks` | Module JMH microbenchmarks (`-Pbenchmark`) đo overhead từng câu lệnh *(không phát hành)* |
| `demo` | Ứng dụng demo Spring Boot 3 + Docker Compose mô phỏng bài toán fintech/banking |

## Cài đặt

Đã phát hành trên **Maven Central** (chỉ cần thêm `<dependency>`, không cần khai báo `<repositories>`):

**Maven:**
```xml
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>sql-optz-spring-boot-starter</artifactId>
  <version>0.1.1</version>
</dependency>
```

**Gradle (Kotlin DSL):**
```kotlin
implementation("io.github.wadiobao:sql-optz-spring-boot-starter:0.1.1")
```

**Gradle (Groovy DSL):**
```groovy
implementation 'io.github.wadiobao:sql-optz-spring-boot-starter:0.1.1'
```

Nếu dùng Java/JDBC thuần không qua Spring Boot, thay `artifactId` thành `sql-optz-core` hoặc `sql-optz-jdbc-proxy`.

## Cấu hình nhanh (Spring Boot)

```yaml
sql-optz:
  enabled: true
  default-mode: SUGGEST       # OFF | OBSERVE | SUGGEST | ENFORCE
  dry-run: false
  read-only: false
  strict-semicolon: true
  rules:
    GUARD_MULTI_STATEMENT: ENFORCE
    GUARD_WRITE_WITHOUT_WHERE: ENFORCE
    GUARD_LEDGER_APPEND_ONLY: ENFORCE
  lint:
    large-offset: 1000
  metadata:
    enabled: true
    cache-ttl: 5m
    warmup-tagged-tables: true # Nạp sẵn bảng gắn thẻ @sqloptz:* từ pg_description lúc khởi động
  explain:
    enabled: true              # Chỉ chạy EXPLAIN (FORMAT JSON) — tuyệt đối không dùng ANALYZE
    max-concurrency: 2
    sample-rate: 0.1
    max-per-minute: 30
    dedupe-ttl: 10m
    min-rows-threshold: 1000
    statement-timeout: 500ms
  packs:                       # Tự động nạp các gói RulePack có trên classpath (sql-optz-pack-*)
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
    max-sql-length: 100000     # Tăng thêm nếu dùng truy vấn ORM/Hibernate rất dài
    parse-timeout: 2s
    cache-max-weight: 8000000  # ~8M ký tự SQL template
    cache-expire-after-access: 1h
  datasource:
    unwrap-migrations: true    # Tự động unwrap proxy cho Flyway & Liquibase
    exclude-bean-names: []     # Danh sách tên bean DataSource muốn bỏ qua
```

## Ví dụ sử dụng thực tế

### 1. Bắt lỗi câu lệnh bị chặn tập trung trong Spring Boot (`@RestControllerAdvice`)

Khi một `GUARD` rule ở chế độ `ENFORCE` chặn truy vấn, `sql-optz` ném `SqlGuardViolationException` (kế thừa `SQLException`, được Spring bọc trong `DataAccessException` khi dùng `JdbcTemplate` / JPA) **ngay trước khi câu lệnh chạm tới PostgreSQL**:

```java
@RestControllerAdvice
public class SqlGuardExceptionHandler {

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<Map<String, Object>> handleSqlGuard(DataAccessException ex) {
        Throwable cause = ex.getRootCause();
        if (cause instanceof SqlGuardViolationException violation) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "code", violation.getSQLState(),         // SO001 | SO002 | SO003
                    "rule", violation.getRuleId(),           // vd: GUARD_LEDGER_APPEND_ONLY
                    "statementId", violation.getStatementId(), // mã băm an toàn, không lộ SQL
                    "message", violation.getMessage()
            ));
        }
        throw ex;
    }
}
```

Ví dụ log audit JSON một dòng xuất ra logger `io.github.wadiobao.sqloptz.audit` (tuyệt đối không chứa literal nhạy cảm):

```json
{"event":"SQL_GUARD_AUDIT","timestamp":"2026-12-28T02:15:00Z","ruleId":"GUARD_LEDGER_APPEND_ONLY","severity":"ERROR","mode":"ENFORCE","statementId":"a9f31c02b4e1","message":"append-only ledger table cannot be modified or deleted: ledger_entries"}
```

### 2. Khai báo Allow-list Bảng/Cột hoặc Listener tùy chỉnh (Spring Boot)

Mọi bean `SqlRule` hoặc `SqlGuardListener` bạn khai báo sẽ được `SqlOptzAutoConfiguration` tự động gom vào `RuleRegistry` / `FindingPublisher`:

```java
@Configuration
public class SqlPolicyConfig {

    /** Chỉ cho phép service báo cáo đọc đúng bảng và các cột không nhạy cảm. */
    @Bean
    SqlRule reportingAllowlist() {
        return TableColumnAllowlistRule.builder()
                .allowTable("customers", "id", "full_name", "created_at")
                .allowTable("orders")
                .build();
    }

    /** Đẩy cảnh báo WARN/ERROR sang hệ thống giám sát nội bộ (SIEM / Slack). */
    @Bean
    SqlGuardListener alertingListener() {
        return finding -> {
            if (finding.severity().isAtLeast(Severity.WARN)) {
                // An toàn khi gửi ra ngoài: message và fingerprint không bao giờ chứa dữ liệu literal
                alertClient.send(finding.ruleId(), finding.fingerprint(), finding.message());
            }
        };
    }
}
```

### 3. Tích hợp với Java / JDBC thuần (không dùng Spring Boot)

Bọc trực tiếp `DataSource` (HikariCP hoặc `PGSimpleDataSource`) bằng `SmartDataSourceProxy`:

```java
DataSource rawDs = createHikariDataSource();

SqlStatementParser parser = CachingSqlParser.create(ParserConfig.defaults());
JdbcMetadataExtractor metadata = JdbcMetadataExtractor.nonBlocking(rawDs, Duration.ofMinutes(5), 1_000L);
metadata.warmUpTaggedTables(); // nạp sẵn thẻ @sqloptz:* trước khi nhận traffic

List<SqlRule> rules = new ArrayList<>(RulePresets.allRecommended());
rules.add(LedgerAppendOnlyRule.of("ledger_entries"));
rules.add(PiiColumnAccessRule.advisory());

RuleEngine engine = new RuleEngine(
        parser,
        new RuleRegistry(rules),
        new ModeResolver(Mode.SUGGEST, Map.of(
                "GUARD_MULTI_STATEMENT", Mode.ENFORCE,
                "GUARD_WRITE_WITHOUT_WHERE", Mode.ENFORCE,
                "GUARD_LEDGER_APPEND_ONLY", Mode.ENFORCE
        )),
        Clock.systemUTC(),
        false,
        metadata
);

FindingPublisher publisher = new FindingPublisher(
        Severity.INFO,
        Duration.ofMinutes(1),
        List.of(new AuditLogListener(Severity.ERROR))
);

AsyncExplainAnalyzer explain = new AsyncExplainAnalyzer(
        rawDs, parser, publisher,
        new ExplainConfig(true, 2, 0.10, 30, Duration.ofMinutes(10), 1_000L, Duration.ofMillis(500)),
        ExplainMetrics.NOOP
);

DataSource guardedDs = new SmartDataSourceProxy(rawDs, engine, publisher, explain);

// Câu truy vấn có tham số '?' vẫn được kiểm tra qua ParamHints mà không lưu giá trị nhạy cảm
try (Connection conn = guardedDs.getConnection();
     PreparedStatement ps = conn.prepareStatement(
             "SELECT id FROM customers WHERE email LIKE ? ORDER BY id LIMIT ? OFFSET ?")) {
    ps.setString(1, "%@example.com"); // kích hoạt LINT_LEADING_WILDCARD
    ps.setInt(2, 20);
    ps.setLong(3, 5_000L);            // kích hoạt LINT_LARGE_OFFSET
    ps.executeQuery();
}
```

### 4. Sử dụng `SafeSqlRewriter` (Rewrite có chứng minh an toàn)

```java
SafeSqlRewriter rewriter = new SafeSqlRewriter();

// 1) Mở rộng SELECT * theo đúng thứ tự cột (attnum) của PostgreSQL
RewriteResult r1 = rewriter.rewrite(
        "SELECT u.*, o.order_id FROM users u JOIN orders o ON o.user_id = u.id",
        metadata,
        RewriteOptions.allSafe());
// r1.rewritten() == true
// r1.sql() -> "SELECT u.id, u.email, u.nickname, o.order_id FROM users u JOIN orders o ON o.user_id = u.id"

// 2) Chuyển NOT IN -> NOT EXISTS chỉ khi CẢ HAI cột đều NOT NULL
RewriteResult r2 = rewriter.rewrite(
        "SELECT id FROM users WHERE id NOT IN (SELECT user_id FROM orders)",
        metadata,
        RewriteOptions.allSafe());
// r2.rewritten() == true -> "SELECT id FROM users WHERE NOT EXISTS (SELECT 1 FROM orders WHERE orders.user_id = users.id)"

// 3) Tự động từ chối (fail-safe) nếu cột subquery có thể NULL để bảo toàn ngữ nghĩa 3-valued logic
RewriteResult r3 = rewriter.rewrite(
        "SELECT id FROM users WHERE id NOT IN (SELECT promo_user_id FROM orders)",
        metadata,
        RewriteOptions.allSafe());
// r3.rewritten() == false, r3.sql() giữ nguyên SQL gốc
```

### 5. Escape Hatch có kiểm toán & Kill-Switch thời gian thực *(0.2.0)*

`sql-optz` chủ động **không hỗ trợ** comment hint trong SQL (`/* sql-optz:ignore */`) để tránh nguy cơ kẻ tấn công chèn chỉ thị bỏ qua guard qua SQL injection. Thay vào đó, sử dụng scope Java/Spring hoặc Actuator:

```java
// Phạm vi hẹp nhất: chỉ bỏ qua đúng 1 rule kèm lý do kiểm toán bắt buộc
SqlOptzBypass.suppressRules(
        Set.of("GUARD_WRITE_WITHOUT_WHERE"),
        "JIRA-1420: dọn bảng tạm ban đêm",
        () -> jdbcTemplate.update("DELETE FROM staging_import_buffer")
);

// Annotation Spring AOP (khi có spring-boot-starter-aop trên classpath)
@SqlOptzBypass(rules = {"GUARD_WRITE_WITHOUT_WHERE"}, reason = "JIRA-1420: dọn bảng tạm")
public void purgeStagingBuffer() {
    jdbcTemplate.update("DELETE FROM staging_import_buffer");
}
```

Mọi lần bypass đều ghi nhận finding `ENGINE_BYPASS` và tăng metric `sqloptz.bypass.total{scope="rule"|"all"}`.

**Emergency Kill-Switch qua Spring Boot Actuator (`/actuator/sqloptz`)** — xử lý sự cố trong vài giây mà không cần restart JVM:

```bash
# Xem trạng thái hiện tại
curl -s http://localhost:8080/actuator/sqloptz

# Tắt khẩn cấp toàn cục (zero-parse pass-through)
curl -X POST http://localhost:8080/actuator/sqloptz -H "Content-Type: application/json" -d '{"enabled": false}'

# Hạ 1 rule cụ thể xuống OBSERVE mà vẫn giữ các guard khác
curl -X POST http://localhost:8080/actuator/sqloptz -H "Content-Type: application/json" -d '{"ruleId": "GUARD_WRITE_WITHOUT_WHERE", "mode": "OBSERVE"}'
```

### 6. Lộ trình bật trên Production & Tương thích hệ sinh thái Spring Boot 3

| Thư viện / Framework | Trạng thái | Cơ chế hoạt động |
|---|---|---|
| **HikariCP** | Đã kiểm chứng | Bọc trong suốt; giữ nguyên `unwrap(HikariDataSource.class)` và lifecycle của pool |
| **Flyway** | Tự động xử lý | Tự động unwrap `SmartDataSourceProxy` qua `FlywayConfigurationCustomizer` + bỏ qua `@FlywayDataSource` |
| **Liquibase** | Tự động xử lý | Tự động unwrap `SpringLiquibase` trước khi khởi chạy + bỏ qua `@LiquibaseDataSource` |
| **Hibernate / Spring Data JPA** | Hỗ trợ | Chặn JDBC trong suốt; tinh chỉnh `sql-optz.parser.max-sql-length` cho truy vấn ORM lớn |
| **JdbcTemplate / jOOQ / MyBatis** | Hỗ trợ | Kiểm tra tham số `?` qua `ParamHints`; dùng `SqlOptzBypass` cho tác vụ bảo trì/batch |

Xem hướng dẫn triển khai chi tiết 3 tuần tại [docs/rollout-playbook.md](docs/rollout-playbook.md).

### 7. Gói luật Đa Domain cắm-là-chạy, Gắn thẻ Ngữ nghĩa PostgreSQL & Mở rộng SPI *(0.4.0)*

#### Cài đặt Gói luật theo Domain (`sql-optz-pack-*`)
Chỉ cần thêm đúng gói domain mà service cần — mỗi pack chỉ phụ thuộc `sql-optz-core` và tự động đăng ký qua `ServiceLoader` dưới cấu hình `sql-optz.packs.<id>.*`:

```xml
<!-- Multi-Tenant SaaS (GUARD_TENANT_ISOLATION, GUARD_TENANT_INSERT_REQUIRED) -->
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>sql-optz-pack-saas</artifactId>
  <version>${sql-optz.version}</version>
</dependency>

<!-- AI / Text-to-SQL Sandbox (GUARD_AI_SANDBOX, GUARD_COMPLEXITY_BUDGET) -->
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>sql-optz-pack-ai-sandbox</artifactId>
  <version>${sql-optz.version}</version>
</dependency>

<!-- Fintech & Banking (GUARD_LEDGER_APPEND_ONLY, GUARD/LINT_PII_COLUMN_ACCESS) -->
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>sql-optz-pack-fintech</artifactId>
  <version>${sql-optz.version}</version>
</dependency>
```

#### Gắn thẻ Ngữ nghĩa trực tiếp trên PostgreSQL (`COMMENT ON TABLE / COLUMN`)
Thay vì lặp lại danh sách tên bảng nhạy cảm ở YAML của từng microservice, DBA chỉ cần đánh dấu 1 lần trên PostgreSQL (được `JdbcMetadataExtractor` đọc từ `pg_description` với **0 round-trip bổ sung**):

```sql
COMMENT ON TABLE ledger_entries IS 'Sổ cái bất biến @sqloptz:append-only';
COMMENT ON TABLE invoices       IS 'Hóa đơn khách hàng @sqloptz:tenant-scoped(tenant_id)';
COMMENT ON TABLE plans          IS 'Danh mục dùng chung @sqloptz:global';
COMMENT ON COLUMN users.ssn     IS 'Mã định danh cá nhân @sqloptz:pii';
```

Bật `sql-optz.metadata.warmup-tagged-tables: true` để nạp sẵn toàn bộ bảng có thẻ `@sqloptz:*` lúc khởi động, loại bỏ cửa sổ cold-start fail-open.

#### Độc lập Kiến trúc qua SPI
`sql-optz-core` khóa chặt ranh giới Public API (kiểm tra tự động trong CI qua `PublicApiBoundaryTest`), không để lộ JSqlParser, Caffeine hay Micrometer ra API công khai:
- **Hoán đổi SQL Parser:** khai báo `@Bean SqlParserBackend` (hoặc `META-INF/services/...SqlParserBackend`) để cắm `libpg_query` (JNI/FFM) mà không sửa 1 dòng code nào ở `RuleEngine` hay bộ luật.
- **Hoán đổi Cache:** khai báo `@Bean SqlOptzCacheFactory` để thay adapter Caffeine mặc định (`CaffeineSqlOptzCache`).
- **Hoán đổi Telemetry:** `sql-optz-core` không phụ thuộc Micrometer; tự triển khai `EvaluationMetrics` / `ExplainMetrics` / `SqlGuardListener` cho OpenTelemetry hoặc dùng `sql-optz-micrometer`.

## Hiệu năng & Bộ nhớ (JMH Benchmarks)

Đo thực tế với **JMH 1.37** trên **JDK 17.0.12 (HotSpot 64-Bit)** cho truy vấn PostgreSQL `JOIN` 2 bảng (`AverageTime` + `SampleTime`, 1 luồng, cache AST đã ấm):

| Benchmark | Trung bình | p50 | p95 | p99 | Ý nghĩa |
|---|---|---|---|---|---|
| `rawPreparedStatementBaseline` | `0.004 µs` | `<0.10 µs` | `0.10 µs` | `0.10 µs` | JDBC stub thuần (không có proxy) |
| `parseCacheHit` | `0.064 µs` | `0.10 µs` | `0.20 µs` | `1.10 µs` | Tra cứu Caffeine cache `SqlStatementInfo` |
| `runtimeKillSwitchDisabled` | `0.213 µs` | `0.20 µs` | `0.40 µs` | `0.50 µs` | Đi thẳng qua proxy khi tắt kill-switch `/actuator/sqloptz` |
| `evaluateFullRulePackCached` | `1.35 µs` | `1.20 µs` | `3.20 µs` | `3.40 µs` | Chạy trọn bộ rule khuyến nghị + fintech trên AST đã cache |
| `proxyPreparedStatementExecute` | `1.73 µs` | `1.50 µs` | `3.60 µs` | `3.80 µs` | Toàn trình `SmartDataSourceProxy` + `ParamHints` + full rules (**+1.72 µs** so với JDBC thuần) |
| `parseCacheMiss` | `392.5 µs` | `354.3 µs` | `547.8 µs` | `1,028.6 µs` | Parse JSqlParser lần đầu (chỉ tốn 1 lần cho mỗi SQL template mới) |

**Dung lượng RAM Caffeine Cache** (`CacheMemoryEstimator` — node AST nặng của JSqlParser được giải phóng ngay, chỉ cache bản tóm tắt immutable nhẹ):
- **1.000 SQL template khác nhau**: `1.32 MB` (~`1.39 KB`/mục, 0 eviction)
- **10.000 SQL template khác nhau**: `12.36 MB` (~`1.30 KB`/mục, 0 eviction)

> Ở trạng thái ổn định (warm cache), `sql-optz` chỉ thêm **~1.7 µs trung bình (`p99 = 3.8 µs`)** mỗi câu lệnh — không đáng kể so với 1–5 ms độ trễ mạng tới PostgreSQL.

## Giám sát (Observability), Log & Metrics

Log finding thực tế trên 1 dòng (`io.github.wadiobao.sqloptz.findings`, tự động throttle theo `rule:stmt:mode`, tuyệt đối không lộ literal):

```text
ERROR io.github.wadiobao.sqloptz.findings -- rule=GUARD_WRITE_WITHOUT_WHERE severity=ERROR mode=ENFORCE stmt=f4f8f8c2668e message=UPDATE or DELETE without an effective WHERE clause would affect every row suggestion=Add a selective WHERE clause, or run the statement outside the guarded connection
WARN  io.github.wadiobao.sqloptz.findings -- rule=LINT_LEADING_WILDCARD severity=WARN mode=SUGGEST stmt=8b21c4e9a103 message=LIKE/ILIKE pattern starts with a wildcard and cannot use a standard B-tree index suggestion=Avoid leading % wildcards or use a PostgreSQL pg_trgm GIN/GiST index
```

Danh sách Micrometer metrics tự động đăng ký khi có `MeterRegistry`:
- `sqloptz.evaluations.total{outcome="allowed|blocked"}`
- `sqloptz.findings.total{rule,severity,mode}`
- `sqloptz.parser.failures.total{status="failed|timeout|too_long"}`
- `sqloptz.bypass.total{scope="all|rule|kill_switch"}`
- `sqloptz.explain.total{result="executed|skipped_*|error"}`
- `sqloptz.parser.cache.{hits,misses,evictions}`

Xem chi tiết mã lỗi SQLState (`SO001`–`SO003`), rule cảnh báo Prometheus YAML và PromQL Grafana tại [docs/observability.md](docs/observability.md).

## Bộ Rule tích hợp

| Rule ID | Nhóm | Mức độ | Mô tả |
|---|---|---|---|
| `GUARD_MULTI_STATEMENT` | `GUARD` | `ERROR` | Chặn multi-statement (hỗ trợ chế độ nghiêm ngặt cấm `;` bên trong) |
| `GUARD_READ_ONLY` | `GUARD` | `ERROR` | Chặn DML, DDL, đổi phiên/giao dịch, câu lệnh opaque và hàm ngoài allowlist |
| `GUARD_TABLE_COLUMN_ALLOWLIST` | `GUARD` | `ERROR` | Chỉ cho phép truy cập bảng và cột được khai báo |
| `GUARD_WRITE_WITHOUT_WHERE` | `GUARD` | `ERROR` | Chặn `UPDATE`/`DELETE` thiếu `WHERE` hoặc dùng tautology (`1 = 1`, `true`), kể cả trong CTE |
| `GUARD_LEDGER_APPEND_ONLY` *(pack-fintech)* | `GUARD` | `ERROR` | Bảo vệ tính bất biến append-only cho bảng cấu hình hoặc gắn thẻ `@sqloptz:append-only` (chặn `UPDATE`/`DELETE`/`ON CONFLICT DO UPDATE`/CTE) |
| `GUARD_TENANT_ISOLATION` *(pack-saas, 0.4.0)* | `GUARD` | `ERROR` | Ép điều kiện `AND tenant_id = ?` trên mọi khối `SELECT`/`UPDATE`/`DELETE` (kể cả CTE, subquery, join; chặn lách qua `OR` và `tenant_id = tenant_id`) |
| `GUARD_TENANT_INSERT_REQUIRED` *(pack-saas, 0.4.0)* | `GUARD` | `ERROR` | Bắt buộc `INSERT` vào bảng tenant liệt kê rõ danh sách cột và có cột `tenant_id` |
| `GUARD_AI_SANDBOX` *(pack-ai-sandbox, 0.4.0)* | `GUARD` | `ERROR` | Hộp cát chỉ đọc cho SQL do LLM/BI sinh: chặn ghi dữ liệu, hàm nguy hiểm (`pg_sleep`, `pg_read_file`), bảng hệ thống (`pg_catalog`), khóa hàng và thiếu/`LIMIT > maxRows` |
| `GUARD_COMPLEXITY_BUDGET` *(pack-ai-sandbox, 0.4.0)* | `GUARD` | `ERROR` | Giới hạn số `JOIN`, độ sâu subquery, số CTE; chặn Cartesian join (`CROSS JOIN` / comma-join) và vòng lặp `WITH RECURSIVE` |
| `LINT_SELECT_STAR` | `LINT` | `INFO` | Cảnh báo `SELECT *` / `SELECT t.*` (bỏ qua `COUNT(*)`) |
| `LINT_LEADING_WILDCARD` | `LINT` | `WARN` | Cảnh báo `LIKE`/`ILIKE` bắt đầu bằng `%` (cả literal lẫn tham số `?`) |
| `LINT_LARGE_OFFSET` | `LINT` | `WARN` | Cảnh báo `OFFSET` vượt ngưỡng (mặc định `1000`, cả literal lẫn `?`) |
| `LINT_FUNCTION_ON_INDEXED_COLUMN` | `LINT` | `WARN` | Cảnh báo hàm bọc cột dẫn đầu của B-tree index (tôn trọng functional/expression index của PostgreSQL) |
| `LINT_IMPLICIT_TYPE_CAST` *(0.3.0)* | `LINT` | `WARN` | Đối chiếu kiểu cột PostgreSQL với `ParamType` của `PreparedStatement` để bắt ép kiểu ngầm làm hỏng B-tree index |
| `LINT_INDEX_LEFTMOST_PREFIX` *(0.3.0)* | `LINT` | `WARN` | Cảnh báo truy vấn lọc cột sau của composite B-tree index nhưng bỏ qua cột dẫn đầu |
| `LINT_UNBOUNDED_SELECT` *(0.3.0)* | `LINT` | `WARN` | Cảnh báo `SELECT` không có `LIMIT`/aggregate trên bảng lớn (`reltuples >= 100k`), tự bỏ qua tra cứu điểm theo PK/Unique |
| `LINT_UNINDEXED_FOREIGN_KEY` *(0.3.0)* | `LINT` | `WARN` | Cảnh báo `DELETE`/`UPDATE` bảng cha hoặc `JOIN` bảng con khi khóa ngoại thiếu index, gợi ý `CREATE INDEX CONCURRENTLY` |
| `LINT_LARGE_IN_LIST` *(0.3.0)* | `LINT` | `WARN` | Cảnh báo danh sách `IN (?, ...)` > 100 phần tử, gợi ý dùng mảng PostgreSQL (`= ANY(?)`) |
| `LINT_N_PLUS_ONE` *(0.3.0)* | JDBC Lifecycle | `WARN` | Bắt lỗi N+1 ngay tại tầng JDBC khi lặp lại cùng một `SELECT` trong 1 transaction/session (bỏ qua `addBatch()`) |
| `GUARD_LONG_TRANSACTION` *(0.3.0)* | JDBC Lifecycle | `WARN` | Giám sát transaction mở quá lâu / `idle in transaction` (> 5s hoặc > 100 câu lệnh; hỗ trợ bật `ENFORCE`) |
| `LINT_PII_COLUMN_ACCESS` | `LINT` / `GUARD` | `WARN` / `ERROR` | Cảnh báo hoặc chặn truy cập cột PII (kể cả qua `SELECT *` khi có `SchemaMetadata`) |
| `EXPLAIN_*` (`SEQ_SCAN`, `HIGH_COST_SORT`, `NESTED_LOOP_HIGH_ROWS`, `INEFFICIENT_INDEX_FILTER`, `STALE_STATS`) | Async Explain | `WARN` | Phân tích 5 tín hiệu từ `EXPLAIN (FORMAT JSON)` & `pg_stat_user_tables` (tuyệt đối không chạy `ANALYZE`) |

Xem thêm [docs/rules.md](docs/rules.md) và [docs/limitations.md](docs/limitations.md) về ranh giới bảo mật (lớp phòng thủ chính luôn là vai trò DB quyền tối thiểu chỉ có `SELECT` và `setReadOnly(true)`).

## Rewrite SQL an toàn (`SafeSqlRewriter`)

- **Mở rộng `SELECT *`**: Tự động mở rộng `*` và `alias.*` theo đúng thứ tự `attnum` của PostgreSQL khi biết đầy đủ `SchemaMetadata` và không có `NATURAL`/`USING` join.
- **Chuyển `NOT IN` -> `NOT EXISTS`**: Chỉ thực hiện khi chứng minh được **cả hai cột** đều `NOT NULL` trong `SchemaMetadata`; từ chối ngay nếu có cột nullable để bảo toàn ngữ nghĩa 3-valued logic của `NULL`.
- **Gom chuỗi `OR` -> `IN (...)`** *(0.3.0)*: Gom `col = v1 OR col = v2 ...` trên cùng một cột với hằng số khác `NULL` hoặc `?` thành `col IN (v1, v2, ...)`.
- **Xóa `ORDER BY` thừa trong subquery** *(0.3.0)*: Bỏ `ORDER BY` trong subquery không có `LIMIT`/`OFFSET`/`FETCH` và `DISTINCT`/`DISTINCT ON` (giữ nguyên khi truy vấn ngoài dùng `string_agg`/`array_agg`).
- Được kiểm chứng tương đương ngữ nghĩa 100% trên PostgreSQL thật qua `DifferentialRewriteIT`.

### Kiểm thử sớm trong CI (`sql-optz-junit`, *0.3.0*)

Tự động đánh đỏ Pull Request khi bài integration test phát sinh lỗi `LINT_N_PLUS_ONE`, `LINT_IMPLICIT_TYPE_CAST` hoặc bất kỳ cảnh báo `WARN`/`ERROR` nào:

```java
@SpringBootTest(properties = "sql-optz.testing.record-findings=true")
class OrderServiceIT {

    @Test
    @AssertSqlOptzClean(failOnRules = {"LINT_SELECT_STAR"})
    void listOrdersShouldHaveNoNPlusOneOrImplicitCasts() {
        orderService.listRecentOrders(42L);
    }
}
```

## So sánh với `datasource-proxy` và `p6spy`

| Tiêu chí | `sql-optz` | `datasource-proxy` | `p6spy` |
|---|---|---|---|
| **Mục tiêu chính** | Guard bảo mật fail-closed + lint/explain cho PostgreSQL | Listener / tracing thực thi JDBC | Ghi log & đo thời gian SQL |
| **Chặn fail-closed trước DB** | Tích hợp sẵn (`SqlGuardViolationException`, `SO001`–`SO003`) | Phải tự viết listener | Không |
| **Phân tích AST & hiệu ứng PostgreSQL** | Tích hợp sẵn (JSqlParser + Caffeine summary cache) | Không | Không |
| **Lint nhận biết schema & expression index** | Tích hợp sẵn (`JdbcMetadataExtractor` + `pg_catalog`) | Không | Không |
| **Rule Fintech & JSON Audit Log** | Tích hợp sẵn (`LedgerAppendOnlyRule`, `PiiColumnAccessRule`, `AuditLogListener`) | Không | Không |
| **An toàn literal & `ParamHints`** | Không bao giờ log literal SQL; kiểm tra `?` an toàn | Log tham số nếu bật | Log tham số |
| **Spring Boot Starter** | Auto-config qua `BeanPostProcessor` | Qua starter bên thứ ba | Qua starter bên thứ ba / URL driver |

## Build, Kiểm thử, Mutation & Benchmark

Yêu cầu Java 17+:

```bash
# Unit test & property-based test (không cần Docker)
./mvnw -B test

# Kiểm thử đầy đủ với Testcontainers PostgreSQL & DifferentialRewriteIT
./mvnw -B verify

# Mutation testing (PIT)
./mvnw -B -Pmutation -pl core test-compile org.pitest:pitest-maven:mutationCoverage

# JMH benchmark (avgt + sample p50/p95/p99) & đo bộ nhớ Caffeine cache
./mvnw -B -Pbenchmark -pl benchmarks -am -DskipTests package
java -jar benchmarks/target/benchmarks.jar
java -cp benchmarks/target/benchmarks.jar io.github.wadiobao.sqloptz.bench.CacheMemoryEstimator
```

## Chạy Demo Full-Stack (PostgreSQL + Spring Boot + Next.js trong 1 Compose)

Khởi chạy trọn bộ **PostgreSQL 16 + Backend Spring Boot 3** (tự kéo `sql-optz-spring-boot-starter:0.1.1` từ Maven Central) **+ Frontend Next.js** chỉ bằng 1 lệnh:

```bash
cd demo
docker compose up --build
```

- **Giao diện Demo (Frontend)**: http://localhost:3000 (bảng KPI thời gian thực, kích hoạt nhanh các tình huống Guard / Lint / Fintech / Async EXPLAIN, SQL Playground + xem trước `SafeSqlRewriter`, luồng Findings & Audit JSON trực tiếp)
- **Backend API**: http://localhost:8080 (`GET /demo/customers`, `GET /demo/pii`, `GET /demo/non-sargable`, `GET /demo/slow-search`, `GET /demo/seq-scan`, `POST /demo/ledger/append`, `POST /demo/ledger/tamper`, `POST /demo/playground`, `GET /actuator/metrics/sqloptz.evaluations.total`)
- **PostgreSQL 16**: `localhost:5432` (`fintech_demo`)

## Tài liệu & Quản trị mã nguồn mở

- [Danh sách Rule](docs/rules.md) | [Ranh giới bảo mật](docs/limitations.md)
- [Observability, Metrics & Cảnh báo](docs/observability.md) | [Playbook triển khai Production](docs/rollout-playbook.md)
- [Changelog](CHANGELOG.md) | [Chính sách bảo mật](SECURITY.md) | [Hướng dẫn đóng góp](CONTRIBUTING.md) | [Giấy phép Apache-2.0](LICENSE)
