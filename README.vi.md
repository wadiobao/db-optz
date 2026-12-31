<div align="center">

# db-optz

**Tường lửa bảo mật CSDL đa mô hình (PostgreSQL & MongoDB), phòng thủ Anti-IDOR thời gian thực, linter hiệu năng, bộ rewrite SQL an toàn và phân tích `EXPLAIN` bất đồng bộ cho Java 17+ & Spring Boot 3.**

[![CI](https://github.com/wadiobao/db-optz/actions/workflows/ci.yml/badge.svg)](https://github.com/wadiobao/db-optz/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.wadiobao/db-optz-spring-boot-starter?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.wadiobao/db-optz-spring-boot-starter)
[![Javadoc](https://img.shields.io/badge/Javadoc-GitHub%20Pages-0A66C2?logo=openjdk&logoColor=white)](https://wadiobao.github.io/db-optz/)
[![Java](https://img.shields.io/badge/Java-17%2B-ED8B00?logo=openjdk&logoColor=white)](https://adoptium.net/)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-15%20%7C%2016%20%7C%2017-4169E1?logo=postgresql&logoColor=white)](https://www.postgresql.org/)
[![MongoDB](https://img.shields.io/badge/MongoDB-5%20%7C%206%20%7C%207%20%7C%208-00684A?logo=mongodb&logoColor=white)](https://www.mongodb.com/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.x-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

[English](README.md) | **Tiếng Việt**

[Bắt đầu nhanh](#bắt-đầu-nhanh-2-phút) • [Tối ưu Truy vấn](#bộ-tối-ưu-truy-vấn--db-optz-giúp-tối-ưu-những-gì) • [MongoDB NoSQL](#quản-trị-nosql-mongodb) • [Anti-IDOR](#phòng-thủ-anti-idor-xuyên-sql--mongodb) • [Domain Packs](#các-gói-luật-đa-domain-rule-packs) • [Kiến trúc & SPI](#kiến-trúc--độc-lập-spi) • [Benchmark](#hiệu-năng--bộ-nhớ) • [Danh sách Rule](docs/rules.md) • [Demo](#chạy-demo-polyglot-full-stack)

</div>

---

## Tại sao chọn `db-optz`?

Phần lớn sự cố CSDL nghiêm trọng lọt qua phân tích tĩnh và code review vì truy vấn ORM tự sinh, kiểu tham số JDBC `?`, pipeline lười `FindIterable` của MongoDB, chỉ mục thật và vòng lặp N+1 chỉ xuất hiện **lúc chạy thật (runtime)**. `db-optz` chặn trực tiếp trong tiến trình tại tầng driver (`SmartDataSourceProxy` **~1.7 µs** cho JDBC, `SmartMongoClientProxy` cho MongoDB) với **0 bước nhảy mạng**:

- **Bảo vệ Fail-Closed đa mô hình (SQL & NoSQL):** Chặn xóa/sửa thiếu điều kiện hoặc hằng đúng (`1 = 1`, `$or: [..., {$nor: []}]`), SQL multi-statement injection, JavaScript phía server trên MongoDB (`$where`, `$function`, `$accumulator`), tấn công DoS BSON DAG/độ sâu trước Codec, và cú pháp bất định *trước khi* chạm PostgreSQL/MongoDB (`GuardViolation`).
- **Phòng thủ Anti-IDOR thời gian thực xuyên CSDL (`OptzTenantContext`):** Gắn tenant đã xác thực 1 lần ở tầng Filter; `db-optz` tự đối chiếu tham số JDBC `?` (gồm cả `addBatch()`), literal SQL (qua SHA-256), và bộ lọc/ghi BSON trên MongoDB **tại chỗ trong RAM mà tuyệt đối không ghi dữ liệu thật ra log**.
- **Trí tuệ hiệu năng độc quyền tầng Driver:** Phát hiện biểu thức non-sargable (`price * 2 > ?`, `id::text = ?`), ép kiểu ngầm tham số JDBC & lệch họ kiểu khóa `JOIN` (`ParamType` & `JoinKeyPair` vs `pg_attribute`), vi phạm cột dẫn đầu composite index, khóa ngoại thiếu index, băm nát plan cache do `IN (...)` biến thiên độ dài (`LINT_PLAN_CACHE_IN_LIST_THRASHING`), `$regex` không neo/`i`/`m` trên MongoDB, `OFFSET`/`.skip()` sâu, vòng lặp N+1 (cả SQL & MongoDB), giao dịch mở quá lâu / `idle in transaction`, và phân tích `EXPLAIN` nền không thực thi thật (`EXPLAIN (FORMAT JSON)` trên PostgreSQL kèm sinh DDL ESR/covering `INCLUDE` & cảnh báo tràn đĩa `work_mem` + phễu 5 cổng `QUERY_PLANNER` cho Classic/SBE/Sharded/Aggregate kèm gợi ý ESR & `_id: 0` trên MongoDB 5–8).
- **Giám sát Zero-Literal & Mặt phẳng Điều khiển hợp nhất:** Chỉ ghi dấu vân tay SHA-256 (an toàn PCI-DSS/GDPR), xuất JSON audit SIEM, và dùng chung **1 endpoint `/actuator/dboptz`** điều khiển sống Kill-Switch / Dry-Run / chế độ từng luật cho **cả SQL lẫn MongoDB** (mặc định khóa thao tác ghi bằng `db-optz.actuator.allow-write=false`).
- **Microkernel + Domain Rule Packs cắm-là-chạy:** Cắm thêm gói [Multi-Tenant SaaS](packs/saas/README.md), [AI / Text-to-SQL Sandbox](packs/ai-sandbox/README.md), [Fintech](packs/fintech/README.md) và [MongoDB NoSQL](nosql/mongo/README.md) — kèm cổng CI `@AssertDbOptzClean` (`db-optz-junit`).

```mermaid
flowchart LR
    App["Ứng dụng Spring Boot / Java\n(OptzTenantContext · OptzBypass)"] --> SQLP["SmartDataSourceProxy\n(JDBC · ~1.7 µs)"]
    App --> MongoP["SmartMongoClientProxy\n(Proxy 5 tầng Lazy Gate)"]
    SQLP --> SQLE["SQL RuleEngine + Packs\n+ N+1 / Transaction theo Connection"]
    MongoP --> MongoE["MongoRuleEngine (10 Luật lõi + Packs)\n+ Pre-Codec DoS + BSON Shape"]
    SQLE -->|Chặn| Reject["GuardViolation\n(Chưa chạm DB · 0 I/O)"]
    MongoE -->|Chặn| Reject
    SQLE -->|Hợp lệ| PG[("PostgreSQL 15–17")]
    MongoE -->|Hợp lệ| MG[("MongoDB 5–8")]
    SQLE -.-> Kernel["db-optz-kernel (Thuần JDK)\nRuntimeControl (/actuator/dboptz) · SIEM · Micrometer"]
    MongoE -.-> Kernel
```

---

## Bắt đầu nhanh (< 2 phút)

### 1. Chọn Plugin theo Kiến trúc 2 Trục (Two-Axis Plugin Architecture)

`db-optz-spring-boot-starter` là **starter thuần kernel** (0 SQL/JSqlParser, 0 MongoDB, 0 Domain Pack). Chỉ cần cắm thêm **Plugin Database** và **Domain Pack** đúng với hệ thống của bạn:

| Nhu cầu dự án | Dependencies cần thêm |
|---|---|
| **Chỉ dùng PostgreSQL** (0 MongoDB) | `db-optz-spring-boot-starter` + `db-optz-dialect-postgres` |
| **Chỉ dùng MongoDB** (0 SQL / JSqlParser) | `db-optz-spring-boot-starter` + `db-optz-mongo` |
| **Đa DB (PostgreSQL + MongoDB)** | `db-optz-spring-boot-starter` + `db-optz-dialect-postgres` + `db-optz-mongo` |
| **+ Domain Packs tùy chọn** (tự nhận qua `ServiceLoader`) | `db-optz-pack-saas` (SQL + Mongo), `db-optz-pack-ai-sandbox` (SQL + Mongo), `db-optz-pack-optimizer` (SQL + Mongo), `db-optz-pack-fintech` (SQL) |

**Maven (Ví dụ PostgreSQL)**
```xml
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-spring-boot-starter</artifactId>
  <version>0.5.0-SNAPSHOT</version>
</dependency>
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-dialect-postgres</artifactId>
  <version>0.5.0-SNAPSHOT</version>
</dependency>
```

**Gradle (Kotlin DSL)**
```kotlin
implementation("io.github.wadiobao:db-optz-spring-boot-starter:0.5.0-SNAPSHOT")
implementation("io.github.wadiobao:db-optz-dialect-postgres:0.5.0-SNAPSHOT")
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

## Bộ Tối ưu Truy vấn — `db-optz` Giúp Tối ưu Những Gì?

Không chỉ là tường lửa bảo mật, `db-optz` còn là **hệ thống cố vấn tối ưu hiệu năng thời gian thực & bộ viết lại SQL chứng minh an toàn** trên **5 trụ cột** cho **PostgreSQL 15–17**, **Hibernate / Spring Data JPA** và **MongoDB 5–8** — kết hợp phân tích AST/BSON 1 lượt, metadata catalog/thống kê nền (`pg_index`, `pg_stats`, `SHOW work_mem`) và `EXPLAIN` bất đồng bộ chỉ chạy Planner:

| Trụ cột Tối ưu | PostgreSQL 15–17 & Hibernate/JPA | MongoDB 5–8 |
|---|---|---|
| **1. Tối ưu Index & Tự sinh DDL chuẩn ESR** | • Phát hiện hàm/toán tử/ép kiểu phá index (`LOWER(email)`, `price * 2 > ?`, `id::text = ?`), lệch kiểu tham số JDBC & lệch họ khóa `JOIN`, vi phạm cột dẫn đầu composite index, `ORDER BY` trộn chiều (`ASC, DESC`), `ILIKE` thiếu `pg_trgm`, cột lệch tần suất (`pg_stats` MCV `< 5%`) cho Partial Index, và `OR` vắt ngang nhiều bảng.<br>• Tự tổng hợp DDL **`CREATE INDEX CONCURRENTLY ... INCLUDE (...)`** chuẩn **ESR (`Equality → Sort → Range`)** tôn trọng trần B-Tree 2.704 byte/TOAST, đánh đổi HOT-update, giới hạn 63 byte `NAMEDATALEN` và bảng phân vùng (`ON ONLY`). | • Phát hiện `$regex` không neo / cờ `i` / `m` phá B-Tree, `COLLSCAN`, và `SORT` in-memory nằm trên `IXSCAN` (`MONGO_OPT_ESR_VIOLATION`).<br>• Tự sinh lệnh `db.<coll>.createIndex(...)` đúng chuẩn **ESR** (xếp `$in` đa trị sau `Sort`). |
| **2. Tối ưu JOIN & Chống Bùng nổ Fan-Out** | • Bắt khóa ngoại thiếu index, **nối đa nhánh 1:N** (lỗi Hibernate 2× `JOIN FETCH` nhân $N \times M$), điều kiện `WHERE` non-strict trên `LEFT JOIN` (`COALESCE`/`CASE` chặn `reduce_outer_joins`), `COUNT(DISTINCT)` + `LEFT JOIN` thừa của Spring Data `Page<T>`, và `LEFT JOIN` không dùng. | • Bắt `$lookup` trên `foreignField != "_id"` (`MONGO_OPT_UNINDEXED_LOOKUP`) và `$match` trường gốc đặt muộn sau `$lookup`/`$unwind`/`$group` (`MONGO_OPT_STAGE_ORDER`). |
| **3. Giảm Subquery & Phá Rào CTE** | • Bắt correlated scalar subquery trong `SELECT` (N+1 ở tầng SQL / `SubPlan`), `NOT IN (SELECT ...)` dính bẫy 3VL `NULL`, CTE `AS MATERIALIZED` hoặc tham chiếu `>= 2` lần, `(SELECT COUNT(*) ...) > 0`, lọc phi-aggregate trong `HAVING`, và `UNION` thiếu `ALL`. | • Bắt pipeline-only `$lookup` thiếu `$match` ở stage 0 và `$facet` thiếu `$match` phía trước (đưa cả collection vào nhánh không dùng được index). |
| **4. Chọn lọc Trường & Giảm Payload TOAST** | • Phát hiện `SELECT *`, **cơ hội Covering Index** (`Index Scan` → `Index Only Scan`), **cột TOAST rộng** (`text`/`jsonb`/`bytea`, `avg_width > 512B`) trong API danh sách ORM, và `SELECT DISTINCT` thừa (tôn trọng PG 15+ `UNIQUE NULLS NOT DISTINCT`). | • Phát hiện **quên `_id: 0`** làm mất `PROJECTION_COVERED` index-only scan (tự loại trừ multikey index), `find()` thiếu `.projection(...)`, và `$project` đặt muộn sau `$lookup`. |
| **5. Sát thủ ORM Runtime & Bộ Rewrite An toàn** | • Bắt **Hibernate `HHH90003004` phân trang trên RAM**, **vòng lặp N+1**, **băm nát Plan Cache do `IN (...)`** (`>= 10` độ dài/60s), **`OFFSET` sâu** (tự sinh mẫu Keyset Pagination), giao dịch `idle in transaction`, và **nguy cơ tràn đĩa tạm `work_mem`** (`EXPLAIN_DISK_SPILL_RISK`).<br>• **`SafeSqlRewriter`** hỗ trợ **11 phép biến đổi chứng minh toán học** (bảo toàn 3VL `NULL`, số lượng dòng trùng, nhãn cột và thứ tự `?` JDBC: `SCALAR_COUNT_TO_EXISTS`, `COALESCE_NOT_NULL_ELIMINATION`, `SARGABLE_DATE_FUNC_REWRITE` trên `date`/`timestamp`, `REDUNDANT_DISTINCT_ELIMINATION`, `UNION_TO_UNION_ALL_DISJOINT`, `HAVING_PUSHDOWN_TO_WHERE`, `LEFT_JOIN_TO_INNER_JOIN`). | • Bắt `.skip(N)` sâu, **vòng lặp N+1** theo session/scope, và chạy phễu 5 cổng `QUERY_PLANNER` trên đủ 4 định dạng Classic, SBE (6–8), Sharded và Aggregate. |

> **Hiểu sâu Planner hiện đại — Chống báo nhầm (Zero False Positives):** Không bao giờ báo nhầm `ORDER BY col DESC` đơn cột (PG backward scan miễn phí), CTE tham chiếu 1 lần (PG 12–17 tự inline), `JOIN` `int4 = int8` / `varchar = text`, `OR` đơn bảng đã có đủ B-Tree (`BitmapOr`), không rewrite hàm ngày trên `timestamptz`, bỏ qua `$sort → $match` (Mongo 5–8 tự hoist) và `$lookup` dạng `localField + foreignField + pipeline`. Bật trọn 23 luật tư vấn chuyên sâu bằng cách thêm `db-optz-pack-optimizer` (`db-optz.packs.optimizer.enabled: true`) — xem [packs/optimizer/README.md](packs/optimizer/README.md).

---

## Quản trị NoSQL MongoDB

Chỉ cần thêm `db-optz-mongo` cùng `db-optz-spring-boot-starter` — **0 SQL, 0 `jsqlparser`, 0 JDBC** bị kéo vào dự án. Chỉ thêm `db-optz-pack-saas` hoặc `db-optz-pack-ai-sandbox` nếu bạn cần Multi-Tenant Anti-IDOR hoặc AI Sandbox trên MongoDB (tự phát hiện qua `MongoRulePack` SPI; nếu bật trong YAML mà thiếu JAR pack thì hệ thống fail-fast ngay lúc khởi động):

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
<!-- Tùy chọn thêm Domain Pack đa-DB -->
<dependency>
  <groupId>io.github.wadiobao</groupId>
  <artifactId>db-optz-pack-saas</artifactId>
  <version>0.5.0-SNAPSHOT</version>
</dependency>
```

```yaml
db-optz:
  rules:
    MONGO_GUARD_EMPTY_FILTER_WRITE: ENFORCE
    MONGO_GUARD_NO_SERVER_JS: ENFORCE
    MONGO_GUARD_TENANT_ISOLATION: ENFORCE
    MONGO_GUARD_AI_SANDBOX: ENFORCE
  mongo:
    enabled: true
    tenant:
      enabled: true
      tenant-field: tenantId
      verify-tenant-context: true
      tenant-collections: [customer_profiles, orders]
    ai-sandbox:
      enabled: true
      max-rows: 100
      denied-fields: [passwordHash, apiSecret, "*_secret", "*_token"]
    explain:
      enabled: true
      sample-rate: 0.1           # Phễu 5 cổng QUERY_PLANNER (Classic / SBE / Sharded / Aggregate)
```

Xem chi tiết bộ luật lõi MongoDB & `MongoRulePack` SPI tại [nosql/mongo/README.md](nosql/mongo/README.md).

---

## Phòng thủ Anti-IDOR xuyên SQL & MongoDB

Kiểm tra cấu trúc chỉ chứng minh được câu lệnh *có viết* `WHERE tenant_id = ?` hoặc `{ tenantId: ? }`, nhưng không ngăn được tấn công IDOR ngang khi Tenant A cố tình truyền mã của Tenant B. Gắn `OptzTenantContext` 1 lần ở Filter xác thực để bảo vệ đồng thời **cả PostgreSQL lẫn MongoDB** mà không ghi giá trị thật ra log:

```java
@Component
public class TenantContextFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        try (OptzTenantContext.Scope ignored = OptzTenantContext.open(resolveTenantFromJwt(req))) {
            chain.doFilter(req, res);
        }
    }
}
```

---

## Các Gói luật Đa Domain (Polyglot Rule Packs)

Các luật nghiệp vụ chuyên ngành được đóng gói độc lập với dependency `<optional>true</optional>` cho từng engine DB (thêm pack không bao giờ kéo nhầm engine DB bạn không dùng), tự đăng ký qua `java.util.ServiceLoader` (`RulePack` + `MongoRulePack`) với cơ chế fail-fast khi khởi động:

| Gói Domain | Artifact | Hỗ trợ DB | Luật cốt lõi | Tài liệu chi tiết |
|---|---|---|---|---|
| **Multi-Tenant SaaS** | `db-optz-pack-saas` | SQL + MongoDB | `GUARD_TENANT_ISOLATION`, `GUARD_TENANT_INSERT_REQUIRED`, `MONGO_GUARD_TENANT_ISOLATION`, `MONGO_GUARD_TENANT_INSERT_REQUIRED` | [packs/saas/README.md](packs/saas/README.md) |
| **AI / Text-to-Query Sandbox** | `db-optz-pack-ai-sandbox` | SQL + MongoDB | `GUARD_AI_SANDBOX`, `GUARD_COMPLEXITY_BUDGET`, `MONGO_GUARD_AI_SANDBOX` | [packs/ai-sandbox/README.md](packs/ai-sandbox/README.md) |
| **Fintech & Banking** | `db-optz-pack-fintech` | SQL | `GUARD_LEDGER_APPEND_ONLY`, `GUARD_PII_COLUMN_ACCESS` / `LINT_PII_COLUMN_ACCESS`, `GUARD_BALANCE_ATOMIC_UPDATE`, `GUARD_PII_BULK_EXPORT`, `AUDIT_PII_READ` | [packs/fintech/README.md](packs/fintech/README.md) |
| **Query Optimizer Suite** | `db-optz-pack-optimizer` | SQL + MongoDB | 17 luật tối ưu SQL/PG/Hibernate (`OPT_MIXED_DIRECTION_ORDER_BY`, `OPT_MULTI_ONE_TO_MANY_FANOUT_JOIN`, `OPT_CORRELATED_SELECT_SUBQUERY`, `OPT_TOAST_COLUMN_IN_LIST_QUERY`, `LINT_HIBERNATE_IN_MEMORY_PAGINATION`, ...) + 6 luật MongoDB (`MONGO_OPT_UNINDEXED_LOOKUP`, `MONGO_OPT_STAGE_ORDER`, `MONGO_OPT_FACET_NO_PRIOR_MATCH`, ...) | [packs/optimizer/README.md](packs/optimizer/README.md) |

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
| `db-optz-mongo` | Plugin NoSQL bản địa cho MongoDB chỉ phụ thuộc `db-optz-kernel` (`SmartMongoClientProxy`, 10 luật phổ quát, `MongoRulePack` SPI, phân tích BSON zero-literal, N+1, và 5-gate async `QUERY_PLANNER` `COLLSCAN`/ESR/covered — [nosql/mongo/README.md](nosql/mongo/README.md)) |
| `db-optz-micrometer` | Adapter Micrometer dùng chung cho mọi DB (`MicrometerOptzMetrics`), chỉ phụ thuộc `db-optz-kernel` |
| `db-optz-pack-*` | Các plugin gói luật domain đa-DB (`saas` SQL+Mongo, `ai-sandbox` SQL+Mongo, `fintech` SQL) dùng dependency `<optional>true</optional>` cho từng engine |
| `db-optz-spring-boot-starter` | Starter Spring Boot 3 thuần kernel (`db-optz-kernel` + `db-optz-micrometer`; `DbOptzKernelAutoConfiguration` + `DbOptzSqlAutoConfiguration` tùy chọn + `DbOptzMongoAutoConfiguration` tùy chọn), tự phát hiện `RulePack`/`MongoRulePack`, `/actuator/dboptz` hợp nhất, AOP `@DbOptzBypass`, tự unwrap Flyway/Liquibase |
| `db-optz-junit` | JUnit 5 Extension (`@AssertDbOptzClean`) đánh đỏ CI sớm, chỉ phụ thuộc `db-optz-kernel` |

**Các cổng mở rộng SPI (không cần sửa code lõi):**
- **Thêm SQL Dialect (`SqlDialect`, `MetadataDialect`, `ExplainDialect`):** Cắm thêm JAR dialect qua `META-INF/services` hoặc chọn qua `db-optz.dialect`.
- **Thay SQL Parser (`SqlParserBackend`):** Khai báo `@Bean SqlParserBackend` hoặc `META-INF/services` để cắm `libpg_query` (JNI/FFM).
- **Thay Cache (`OptzCacheFactory`):** Khai báo `@Bean OptzCacheFactory` để thay adapter Caffeine mặc định.
- **Thay Telemetry (`EvaluationMetrics`, `ExplainMetrics`, `GuardListener`):** Tự triển khai cho OpenTelemetry hoặc hệ thống SIEM nội bộ.

---

## Ví dụ sử dụng cốt lõi

### Bắt lỗi truy vấn bị chặn tập trung (`@RestControllerAdvice` — Dùng chung SQL + MongoDB)

Cả `SqlGuardViolationException` và `MongoGuardViolationException` đều triển khai `GuardViolation`:

```java
@RestControllerAdvice
public class DbGuardExceptionHandler {

    @ExceptionHandler({DataAccessException.class, MongoGuardViolationException.class})
    public ResponseEntity<Map<String, Object>> handleDbGuard(Exception ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof GuardViolation v) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                        "engine", v.getEngine(),           // "sql" | "mongodb"
                        "rule", v.getRuleId(),
                        "statementId", v.getStatementId(), // mã băm SHA-256 an toàn, không lộ dữ liệu thật
                        "message", cur.getMessage()
                ));
            }
            cur = cur.getCause();
        }
        throw (ex instanceof RuntimeException re) ? re : new RuntimeException(ex);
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
> **Bảo mật — Bắt buộc khóa chặt `/actuator/dboptz` trên production:** Thao tác ghi `POST /actuator/dboptz` mặc định **được tắt sẵn** (`db-optz.actuator.allow-write: false`) để tránh mở kill-switch ngoài ý muốn. Khi bật `allow-write: true`, hãy khóa chặt endpoint bằng **Spring Security** (chỉ role quản trị/SRE qua `EndpointRequest.to("dboptz")`) và/hoặc cô lập Actuator trên cổng management nội bộ (`management.server.port=8081`, `management.server.address=127.0.0.1`).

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

#### Rewrite SQL an toàn (`SafeSqlRewriter` — 11 phép biến đổi chứng minh toán học)

Kiểm chứng vi sai trên PostgreSQL thật (`DifferentialRewriteIT`), bảo toàn tuyệt đối 3VL (`NULL`),
số lượng dòng trùng lặp (bag cardinality), nhãn cột đầu ra và thứ tự vị trí `?` JDBC (có trần đệ
quy `64` và cơ chế fail-safe):
- `SELECT_STAR_EXPANSION`: mở rộng `SELECT *` / `alias.*` đúng thứ tự `attnum` khi biết đầy đủ `SchemaMetadata`.
- `NOT_IN_TO_NOT_EXISTS`: chuyển `NOT IN` -> `NOT EXISTS` chỉ khi cả 2 vế đều `NOT NULL` và không có `OUTER JOIN`.
- `OR_CHAIN_TO_IN`: gom chuỗi `col = v1 OR col = v2 ...` thành `col IN (v1, v2, ...)`.
- `REDUNDANT_SUBQUERY_ORDER_BY`: xóa `ORDER BY` thừa trong subquery (giữ nguyên khi có `LIMIT`/`OFFSET`, `DISTINCT`, `FOR UPDATE`, tham số `?`, hoặc `string_agg`/`array_agg`).
- `SCALAR_COUNT_TO_EXISTS` *(từ 0.6.0)*: chuyển `(SELECT COUNT(*)/COUNT(1) FROM ...) > 0` / `= 0` (không `GROUP BY`/`HAVING`) thành `[NOT] EXISTS (SELECT 1 FROM ...)`.
- `COALESCE_NOT_NULL_ELIMINATION` *(từ 0.6.0)*: rút gọn `COALESCE(col, fallback...)` -> `col` trên cột `NOT NULL` ngoài nhánh nullable của outer join (cấm `?`, cấm hàm/subquery, kiểm tra chặt biên kiểu tránh thu hẹp `bigint`/`integer`, giữ nguyên nhãn cột `SELECT` chưa đặt alias).
- `SARGABLE_DATE_FUNC_REWRITE` *(từ 0.6.0)*: chuyển `EXTRACT(YEAR FROM d) = YYYY` (`date`/`timestamp without time zone`) và `DATE_TRUNC('day'|'month'|'year', ts) = <00:00:00>` (chỉ `timestamp without time zone` — **cấm tuyệt đối trên `timestamptz`** và các hàm PG tự ép sang `timestamptz`) thành khoảng nửa mở `[start, end)`.
- `REDUNDANT_DISTINCT_ELIMINATION` *(từ 0.6.0)*: xóa `SELECT DISTINCT` khi cột chiếu phủ `PK` hoặc `UNIQUE` (`NOT NULL` / PG 15+ `NULLS NOT DISTINCT`) trên 1 bảng hoặc chuỗi equi-join 1:1/N:1 (bỏ qua `DISTINCT ON` và SRF).
- `UNION_TO_UNION_ALL_DISJOINT` *(từ 0.6.0)*: chuyển `UNION` -> `UNION ALL` chỉ khi chứng minh **đồng thời** tính duy nhất nội nhánh (intra-branch) và tách rời liên nhánh (inter-branch).
- `HAVING_PUSHDOWN_TO_WHERE` *(từ 0.6.0)*: đẩy nhánh `AND` phi-aggregate trong `HAVING` thuộc cột `GROUP BY` thường lên `WHERE` (bọc ngoặc `OR`, bỏ qua `GROUPING SETS`/`ROLLUP`/`CUBE` và tham số `?`).
- `LEFT_JOIN_TO_INNER_JOIN` *(từ 0.6.0)*: chuyển `LEFT JOIN` -> `INNER JOIN` khi `WHERE` có nhánh `AND` ngoài cùng strictly null-rejecting trên bảng phải (bỏ qua `IS NULL`, `COALESCE`, `IS DISTINCT FROM`, `OR`, và `NOT IN (SELECT ...)`).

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
| **JDBC Lifecycle** | `LINT_N_PLUS_ONE`, `LINT_PLAN_CACHE_IN_LIST_THRASHING`, `GUARD_LONG_TRANSACTION` |
| **Async EXPLAIN** | `EXPLAIN_SEQ_SCAN`, `EXPLAIN_HIGH_COST_SORT`, `EXPLAIN_NESTED_LOOP_HIGH_ROWS`, `EXPLAIN_INEFFICIENT_INDEX_FILTER`, `EXPLAIN_STALE_STATS`, `EXPLAIN_DISK_SPILL_RISK`, `OPT_COVERING_INDEX_OPPORTUNITY` |
| **Domain Packs** | [Fintech](packs/fintech/README.md) (`GUARD_LEDGER_APPEND_ONLY`, `PII`), [SaaS](packs/saas/README.md) (`GUARD_TENANT_ISOLATION` + Anti-IDOR, `GUARD_TENANT_INSERT_REQUIRED`), [AI Sandbox](packs/ai-sandbox/README.md) (`GUARD_AI_SANDBOX`, `GUARD_COMPLEXITY_BUDGET`), [Query Optimizer](packs/optimizer/README.md) (17 luật SQL + 6 luật MongoDB chuyên sâu) |
| **MongoDB NoSQL (`db-optz-mongo`)** | [13 Luật MongoDB](nosql/mongo/README.md): `MONGO_GUARD_EMPTY_FILTER_WRITE`, `MONGO_GUARD_NO_SERVER_JS`, `MONGO_GUARD_TENANT_ISOLATION` (+ Anti-IDOR), `MONGO_GUARD_TENANT_INSERT_REQUIRED`, `MONGO_GUARD_READ_ONLY`, `MONGO_GUARD_AI_SANDBOX`, `MONGO_LINT_UNANCHORED_REGEX`, `MONGO_LINT_LARGE_SKIP`, `MONGO_LINT_N_PLUS_ONE`, `MONGO_LINT_COLLSCAN`, `MONGO_LINT_IN_MEMORY_SORT`, `MONGO_OPT_ESR_VIOLATION`, `MONGO_OPT_UNCOVERED_MISSING_ID_EXCLUSION` |

---

## Chạy Demo Polyglot Full-Stack

Giao diện tương tác song ngữ (**VI / EN**) trình diễn **20 kịch bản thực tế** trên **Hibernate ORM, Spring Data JPA, Native SQL, Raw JDBC và MongoDB 7/8**, hỗ trợ thử nhanh 1-click, đổi ngữ cảnh `OptzTenantContext` Anti-IDOR (`Tenant 1 ↔ Tenant 2`), bật/tắt chế độ luật & `Dry-Run` ngay tại chỗ, đối chiếu Không/Có `db-optz`, soi lược đồ PG/Mongo và `SafeSqlRewriter` Playground.

- **Cách 1 — Dùng DB PostgreSQL & MongoDB sẵn có trên máy (mặc định, 0 image DB mới):**
  ```bash
  cd demo
  cp .env.example .env   # điền user/pass DB máy bạn; tự động seed schema & collection lần đầu
  docker compose up --build
  ```
- **Cách 2 — Tự dựng container DB cô lập (`postgres:16-alpine` + `mongo:7`):**
  ```bash
  cd demo
  docker compose -f docker-compose.yml -f docker-compose.local-db.yml up --build
  ```

- **Dashboard:** http://localhost:3000 • **Backend API:** http://localhost:8080 • Xem [demo/README.md](demo/README.md)

---

## Build & Kiểm thử

Yêu cầu **Java 17+**:

```bash
./mvnw -B test        # Unit test, property-based & kiểm tra biên Public API (không cần Docker)
./mvnw -B verify      # Đầy đủ cả Testcontainers PostgreSQL & DifferentialRewriteIT
./mvnw -B -Pbenchmark -pl benchmarks -am -DskipTests package && java -jar benchmarks/target/benchmarks.jar
```

## Tài liệu & Quản trị mã nguồn mở

- [Danh sách Rule](docs/rules.md) • [Hướng dẫn Tối ưu Truy vấn](docs/query-optimization.md) • [Ranh giới bảo mật](docs/limitations.md)
- [Observability, Metrics & Cảnh báo](docs/observability.md) • [Playbook triển khai Production](docs/rollout-playbook.md)
- [Changelog](CHANGELOG.md) • [Chính sách bảo mật](SECURITY.md) • [Hướng dẫn đóng góp](CONTRIBUTING.md) • [Giấy phép Apache-2.0](LICENSE)
