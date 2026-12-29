import type { AccessLayer } from "./types";

export type Locale = "vi" | "en";

export interface ScenarioCopy {
  title: string;
  summary: string;
}

export interface Dictionary {
  nav: {
    lab: string;
    schema: string;
    yaml: string;
    playground: string;
  };
  metrics: {
    allowed: string;
    blocked: string;
    seqScans: string;
    cache: string;
    refreshAria: string;
    backendError: string;
    runFailed: (id: string) => string;
  };
  layers: Record<AccessLayer, { label: string; detail: string }>;
  lab: {
    heading: string;
    subheadingPrefix: string;
    subheadingSuffix: string;
    scenariosTitle: (layerLabel: string) => string;
    executedJava: string;
    runScenario: string;
    executing: string;
    activeYaml: string;
    openYaml: string;
    pgSchema: string;
    inspectDb: string;
    readyHeading: string;
    readyBodyPrefix: string;
    readyBodyMid: string;
    readyBodyEnd: string;
    blockedBeforePg: (sqlState: string, rule: string) => string;
    allowedWithFindings: (count: number) => string;
    allowedCleanly: string;
    sqlIntercepted: (count: number) => string;
    dryRunActive: string;
    killSwitchOff: string;
    stageEmit: string;
    stageCapture: string;
    stagePassedAll: string;
    stageAdvisory: (count: number) => string;
    stageNeverReached: string;
    stageRowsReturned: (count: number) => string;
    actualSqlTitle: (count: number) => string;
    paramTypesOnly: string;
    paramsLabel: string;
    tabFindings: (count: number) => string;
    tabAudit: (count: number) => string;
    tabRows: (count: number) => string;
    noFindings: string;
    noAudit: string;
    blockedNoRows: string;
    noPreviewRows: string;
  };
  schema: {
    loading: string;
    heading: string;
    subheadingPrefix: string;
    subheadingAnd: string;
    tablesTitle: (count: number) => string;
    rowsSuffix: string;
    summaryCounts: (cols: number, idx: number, fks: number, rows: string) => string;
    columnsTitle: string;
    colName: string;
    colType: string;
    colNullable: string;
    colKeyRef: string;
    colTagComment: string;
    indexesTitle: (count: number) => string;
    idxPrimary: string;
    idxUnique: string;
    idxNonUnique: string;
    fksTitle: (count: number) => string;
    noFks: string;
    fkIndexed: string;
    fkUnindexed: string;
    sampleRowsTitle: string;
  };
  yaml: {
    loading: string;
    heading: string;
    subheadingPrefix: string;
    subheadingMid: string;
    subheadingEnd: string;
    engineEnabled: string;
    dryRunMode: string;
    resetOverrides: (count: number) => string;
    highlightingHint: string;
    registeredRules: (count: number) => string;
    defaultFallback: string;
    colRuleId: string;
    colSource: string;
    colCategory: string;
    colYamlMode: string;
    colLiveMode: string;
  };
  playground: {
    heading: string;
    subheadingPrefix: string;
    subheadingAnd: string;
    subheadingEnd: string;
    sqlInput: string;
    evaluate: string;
    evaluating: string;
    emptyState: string;
    allowed: string;
    blocked: (sqlState: string, rule: string) => string;
    rewritten: (list: string) => string;
    unchanged: (reason: string) => string;
    noRewriteReason: string;
    rewriterOutput: string;
    findingsTitle: (count: number) => string;
    noFindings: string;
    presets: { label: string; sql: string }[];
  };
  scenarios: Record<string, ScenarioCopy>;
}

const VI: Dictionary = {
  nav: {
    lab: "Phòng thực thi",
    schema: "Lược đồ PostgreSQL",
    yaml: "Cấu hình YAML & Luật",
    playground: "SQL Playground",
  },
  metrics: {
    allowed: "Cho qua",
    blocked: "Đã chặn",
    seqScans: "Seq Scan",
    cache: "Cache",
    refreshAria: "Làm mới thông số và siêu dữ liệu",
    backendError:
      "Không thể kết nối backend ở cổng :8080. Hãy khởi chạy bằng lệnh docker compose up --build.",
    runFailed: (id) => `Không thể thực thi kịch bản ${id}.`,
  },
  layers: {
    hibernate: { label: "Hibernate ORM", detail: "EntityManager / HQL / Vòng lặp N+1" },
    "spring-jpa": { label: "Spring Data JPA", detail: "JpaRepository / IgnoreCase / Pageable" },
    "native-sql": { label: "Native SQL", detail: "@Query(nativeQuery = true)" },
    jdbc: { label: "Raw JDBC", detail: "PreparedStatement / Statement" },
  },
  lab: {
    heading: "Chặn và phân tích truy vấn trực tiếp qua mọi tầng truy cập dữ liệu Java",
    subheadingPrefix:
      "Chọn tầng truy cập, chạy mã Java thật trên PostgreSQL 16 và quan sát chính xác từng câu SQL đi qua ",
    subheadingSuffix: ".",
    scenariosTitle: (layerLabel) => `Kịch bản ${layerLabel}`,
    executedJava: "Mã Java được thực thi",
    runScenario: "Chạy kịch bản",
    executing: "Đang chạy...",
    activeYaml: "Cấu hình YAML áp dụng",
    openYaml: "Mở YAML",
    pgSchema: "Đối tượng DB liên quan",
    inspectDb: "Soi bảng DB",
    readyHeading: "Sẵn sàng ghi nhận luồng thực thi trực tiếp",
    readyBodyPrefix: "Nhấn ",
    readyBodyMid: " để chạy kịch bản ",
    readyBodyEnd:
      " trên PostgreSQL 16 thật. Màn hình sẽ hiển thị đúng câu SQL do tầng truy cập sinh ra, kiểu tham số JDBC (không lộ giá trị thật), quyết định chặn/cho qua của SmartDataSourceProxy và toàn bộ cảnh báo kèm gợi ý sửa.",
    blockedBeforePg: (sqlState, rule) => `Đã chặn trước khi tới PostgreSQL (${sqlState} / ${rule})`,
    allowedWithFindings: (count) => `Cho qua kèm ${count} phát hiện cảnh báo`,
    allowedCleanly: "Cho qua sạch, không có vi phạm",
    sqlIntercepted: (count) => `${count} câu SQL bị bắt`,
    dryRunActive: "Chế độ Dry-run đang bật",
    killSwitchOff: "Kill-switch đang TẮT",
    stageEmit: "Phát lời gọi JDBC",
    stageCapture: "Bắt SQL & kiểu tham số",
    stagePassedAll: "Vượt qua toàn bộ luật",
    stageAdvisory: (count) => `${count} cảnh báo tư vấn`,
    stageNeverReached: "Chưa chạm DB (0 I/O)",
    stageRowsReturned: (count) => `Trả về ${count} dòng`,
    actualSqlTitle: (count) => `Câu SQL thực tế bị bắt tại JDBC Proxy (${count})`,
    paramTypesOnly: "Chỉ ghi nhận kiểu tham số (tuyệt đối không lộ dữ liệu thật)",
    paramsLabel: "Kiểu tham số:",
    tabFindings: (count) => `Phát hiện (${count})`,
    tabAudit: (count) => `SIEM Audit JSON không lộ dữ liệu (${count})`,
    tabRows: (count) => `Dữ liệu trả về (${count})`,
    noFindings:
      "Không phát sinh cảnh báo nào ở lần chạy này. Hãy thử đổi chế độ luật ở tab Cấu hình YAML & Luật rồi chạy lại để thấy tác động trực tiếp.",
    noAudit: "Chưa có bản ghi kiểm toán SIEM cho lần chạy này.",
    blockedNoRows: "Truy vấn đã bị chặn trước PostgreSQL nên không có dòng nào được đọc.",
    noPreviewRows: "Không có dòng dữ liệu xem trước.",
  },
  schema: {
    loading: "Đang đọc siêu dữ liệu trực tiếp từ pg_catalog của PostgreSQL...",
    heading: "Lược đồ PostgreSQL sống & thẻ ngữ nghĩa @sqloptz:*",
    subheadingPrefix: "Truy vấn trực tiếp từ ",
    subheadingAnd: " và ",
    tablesTitle: (count) => `Danh sách bảng (${count})`,
    rowsSuffix: "dòng",
    summaryCounts: (cols, idx, fks, rows) =>
      `${cols} cột · ${idx} chỉ mục · ${fks} khóa ngoại · ~${rows} dòng`,
    columnsTitle: "Danh sách cột trong bảng",
    colName: "Tên cột",
    colType: "Kiểu PostgreSQL",
    colNullable: "Cho phép NULL",
    colKeyRef: "Khóa / Tham chiếu",
    colTagComment: "Thẻ ngữ nghĩa & chú thích",
    indexesTitle: (count) => `Chỉ mục B-Tree (${count})`,
    idxPrimary: "Khóa chính",
    idxUnique: "Duy nhất",
    idxNonUnique: "Thường",
    fksTitle: (count) => `Khóa ngoại (${count})`,
    noFks: "Bảng này không có khóa ngoại đi ra.",
    fkIndexed: "Đã có Index",
    fkUnindexed: "Chưa có Index (FK)",
    sampleRowsTitle: "Dữ liệu mẫu trực tiếp (LIMIT 5)",
  },
  yaml: {
    loading: "Đang tải application.yml và ma trận luật trực tiếp...",
    heading: "Cấu hình application.yml & điều khiển luật thời gian thực",
    subheadingPrefix: "Xem nguyên văn ",
    subheadingMid: " và thay đổi chế độ từng luật trực tiếp qua ",
    subheadingEnd:
      ". Sau đó quay lại Phòng thực thi để chạy lại cùng câu truy vấn và chứng kiến tác dụng ngay lập tức.",
    engineEnabled: "Bật engine",
    dryRunMode: "Chế độ Dry-run",
    resetOverrides: (count) => `Khôi phục mặc định (${count})`,
    highlightingHint: "Đang tô sáng các khóa liên quan tới kịch bản vừa chọn",
    registeredRules: (count) => `Các luật đang đăng ký (${count})`,
    defaultFallback: "Mặc định toàn cục:",
    colRuleId: "Mã luật",
    colSource: "Nguồn / Pack",
    colCategory: "Nhóm",
    colYamlMode: "Chế độ YAML",
    colLiveMode: "Chế độ trực tiếp",
  },
  playground: {
    heading: "Thử nghiệm RuleEngine & bộ viết lại SQL an toàn (SafeSqlRewriter)",
    subheadingPrefix: "Nhập bất kỳ câu SQL nào để đánh giá thử với ",
    subheadingAnd: " và ",
    subheadingEnd: " dựa trên siêu dữ liệu PostgreSQL thật (không làm thay đổi dữ liệu trong DB).",
    sqlInput: "Câu lệnh SQL đầu vào",
    evaluate: "Đánh giá & xem trước Rewrite",
    evaluating: "Đang phân tích...",
    emptyState:
      "Nhấn nút đánh giá để xem quyết định chặn Fail-Closed, cảnh báo theo schema thật và kết quả viết lại SQL an toàn ngữ nghĩa.",
    allowed: "CHO QUA",
    blocked: (sqlState, rule) => `ĐÃ CHẶN (${sqlState} / ${rule})`,
    rewritten: (list) => `Đã viết lại: ${list}`,
    unchanged: (reason) => `Giữ nguyên (${reason})`,
    noRewriteReason: "không áp dụng phép biến đổi nào",
    rewriterOutput: "Kết quả từ SafeSqlRewriter",
    findingsTitle: (count) => `Danh sách phát hiện (${count})`,
    noFindings: "Không phát hiện vi phạm nào.",
    presets: [
      {
        label: "Mở rộng SELECT * theo đúng thứ tự attnum",
        sql: "SELECT c.*, o.total_cents FROM customers c JOIN orders o ON o.customer_id = c.id AND o.tenant_id = c.tenant_id WHERE c.tenant_id = 1",
      },
      {
        label: "NOT IN -> NOT EXISTS (cả 2 cột đều NOT NULL)",
        sql: "SELECT id, email FROM customers WHERE tenant_id = 1 AND id NOT IN (SELECT customer_id FROM orders WHERE tenant_id = 1)",
      },
      {
        label: "Từ chối NOT IN (ref_customer_id cho phép NULL)",
        sql: "SELECT id, email FROM customers WHERE tenant_id = 1 AND id NOT IN (SELECT ref_customer_id FROM orders WHERE tenant_id = 1)",
      },
      {
        label: "Gom chuỗi OR -> IN (...)",
        sql: "SELECT order_id, total_cents FROM orders WHERE tenant_id = 1 AND (status = 'PAID' OR status = 'SHIPPED' OR status = 'PENDING')",
      },
      {
        label: "Chặn Write CTE xóa sổ cái ledger_entries",
        sql: "WITH wiped AS (DELETE FROM ledger_entries WHERE id = 1 RETURNING *) SELECT * FROM wiped",
      },
    ],
  },
  scenarios: {
    "hibernate-n-plus-one": {
      title: "Vòng lặp N+1 bằng HQL trong 1 Transaction",
      summary:
        "Nạp 12 khách hàng của tenant 1 rồi lặp 12 câu HQL lấy đơn hàng trên cùng 1 phiên @Transactional. Phát sinh 13 câu SQL và kích hoạt LINT_N_PLUS_ONE.",
    },
    "hibernate-entity-pii": {
      title: "HQL tải nguyên Entity làm lộ cột PII (cccd)",
      summary:
        "Lập trình viên chỉ viết HQL trên CustomerEntity mà không gõ SQL. Hibernate tự SELECT cả cột cccd (@sqloptz:pii) và bị bắt tự động.",
    },
    "hibernate-ledger-tamper": {
      title: "HQL UPDATE sửa đổi sổ cái bất biến",
      summary:
        "Lệnh HQL UPDATE sinh ra UPDATE ledger_entries SET amount_cents = 0. Bị chặn fail-closed (SQLState SO001) trước khi chạm PostgreSQL.",
    },
    "jpa-ignore-case-index": {
      title: "Method IgnoreCase tự sinh hàm làm hỏng B-Tree Index",
      summary:
        "findByTenantIdAndEmailIgnoreCase sinh ra upper(email) = upper(?), vô tình vô hiệu hóa chỉ mục idx_customers_email(email).",
    },
    "jpa-missing-tenant": {
      title: "Method JpaRepository quên lọc tenant_id",
      summary:
        "Lập trình viên gọi orderRepository.findByStatus(\"PAID\") mà quên TenantId. Gói SaaS chặn đứng rò rỉ dữ liệu chéo tenant trước khi tới DB.",
    },
    "jpa-deep-pageable": {
      title: "Phân trang sâu bằng Pageable (OFFSET lớn)",
      summary:
        "bigEventRepository.findAll(PageRequest.of(120, 10)) sinh OFFSET 1200 (> large-offset: 1000) và gợi ý chuyển sang Keyset Pagination O(log N).",
    },
    "native-leftmost-prefix": {
      title: "Bỏ qua cột dẫn đầu Composite Index + Async EXPLAIN",
      summary:
        "Native @Query chỉ lọc created_at trong khi chỉ mục ghép là (category, created_at). Kích hoạt LINT_INDEX_LEFTMOST_PREFIX và đẩy EXPLAIN_SEQ_SCAN nền.",
    },
    "native-self-join-leak": {
      title: "Vượt rào Multi-Tenant qua Self-Join (o1 / o2)",
      summary:
        "Câu Native lọc o1.tenant_id = :tid nhưng nối o2 không có ràng buộc tenant. Đồ thị BFS theo từng thực thể phát hiện o2 hở và chặn ngay.",
    },
    "native-global-join-fk": {
      title: "Nối bảng Tenant với @sqloptz:global & Khóa ngoại thiếu Index",
      summary:
        "Nối orders + customers (tenant-scoped) với plans (@sqloptz:global). Vượt qua kiểm tra tenant, đồng thời cảnh báo orders.customer_id thiếu FK index.",
    },
    "jdbc-implicit-cast": {
      title: "PreparedStatement ép kiểu ngầm (Long vào cột VARCHAR)",
      summary:
        "JDBC gắn ps.setLong(2, ...) vào cột customers.phone (VARCHAR). Bắt ngay nhờ đối chiếu ParamType của JDBC với pg_attribute.",
    },
    "jdbc-tautology-delete": {
      title: "Xóa toàn bảng ngụy trang hằng đúng (OR 1 < 2 AND NOT false)",
      summary:
        "Raw Statement gửi câu DELETE có mệnh đề WHERE luôn đúng. Thuật toán rút gọn hằng đưa biểu thức về TRUE và chặn cứng trước DB.",
    },
    "jdbc-multi-statement": {
      title: "Tấn công đa câu lệnh (SELECT 1; DROP TABLE)",
      summary:
        "Raw Statement gửi 2 câu lệnh nối tiếp bằng dấu chấm phẩy. Bị chặn tức thì bởi GUARD_MULTI_STATEMENT.",
    },
  },
};

const EN: Dictionary = {
  nav: {
    lab: "Execution Lab",
    schema: "PostgreSQL Schema",
    yaml: "YAML & Live Rules",
    playground: "SQL Playground",
  },
  metrics: {
    allowed: "Allowed",
    blocked: "Blocked",
    seqScans: "Seq scans",
    cache: "Cache",
    refreshAria: "Refresh telemetry and metadata",
    backendError:
      "Cannot reach backend service on :8080. Start the stack with docker compose up --build.",
    runFailed: (id) => `Failed to execute scenario ${id}.`,
  },
  layers: {
    hibernate: { label: "Hibernate ORM", detail: "EntityManager / HQL / N+1 Loop" },
    "spring-jpa": { label: "Spring Data JPA", detail: "JpaRepository / IgnoreCase / Pageable" },
    "native-sql": { label: "Native SQL", detail: "@Query(nativeQuery = true)" },
    jdbc: { label: "Raw JDBC", detail: "PreparedStatement / Statement" },
  },
  lab: {
    heading: "Intercept live queries across every Java data access layer",
    subheadingPrefix:
      "Select an access layer, run real code against PostgreSQL 16, and inspect the exact SQL captured at ",
    subheadingSuffix: ".",
    scenariosTitle: (layerLabel) => `${layerLabel} scenarios`,
    executedJava: "Executed Java code",
    runScenario: "Run scenario",
    executing: "Executing...",
    activeYaml: "Active YAML config",
    openYaml: "Open YAML",
    pgSchema: "PostgreSQL schema",
    inspectDb: "Inspect DB",
    readyHeading: "Ready to trace live execution",
    readyBodyPrefix: "Click ",
    readyBodyMid: " to execute ",
    readyBodyEnd:
      " against PostgreSQL 16. The workbench will display the exact SQL emitted, bound JDBC parameter types (zero literals), whether SmartDataSourceProxy blocked or allowed it, and all findings.",
    blockedBeforePg: (sqlState, rule) => `Blocked before PostgreSQL (${sqlState} / ${rule})`,
    allowedWithFindings: (count) => `Allowed with ${count} finding(s)`,
    allowedCleanly: "Allowed cleanly",
    sqlIntercepted: (count) => `${count} SQL intercepted`,
    dryRunActive: "Dry-run active",
    killSwitchOff: "Kill-switch OFF",
    stageEmit: "Emits JDBC call",
    stageCapture: "Captures SQL & ParamTypes",
    stagePassedAll: "Passed all rules",
    stageAdvisory: (count) => `${count} advisory finding(s)`,
    stageNeverReached: "Never reached (0 DB I/O)",
    stageRowsReturned: (count) => `${count} row(s) returned`,
    actualSqlTitle: (count) => `Actual SQL intercepted at JDBC proxy (${count})`,
    paramTypesOnly: "Parameter types only (zero literal values)",
    paramsLabel: "Params:",
    tabFindings: (count) => `Findings (${count})`,
    tabAudit: (count) => `Zero-literal SIEM JSON (${count})`,
    tabRows: (count) => `Returned rows (${count})`,
    noFindings:
      "No findings emitted for this execution. Try changing a rule mode in YAML & Live Rules to observe the policy effect immediately.",
    noAudit: "No SIEM audit lines recorded for this execution.",
    blockedNoRows: "Query was blocked before PostgreSQL; zero rows fetched.",
    noPreviewRows: "No preview rows returned.",
  },
  schema: {
    loading: "Loading live schema metadata from PostgreSQL pg_catalog...",
    heading: "Live PostgreSQL schema & semantic tags",
    subheadingPrefix: "Introspected directly from ",
    subheadingAnd: ", and ",
    tablesTitle: (count) => `Tables (${count})`,
    rowsSuffix: "rows",
    summaryCounts: (cols, idx, fks, rows) =>
      `${cols} columns · ${idx} indexes · ${fks} foreign key(s) · ~${rows} rows`,
    columnsTitle: "Columns",
    colName: "Column",
    colType: "PostgreSQL type",
    colNullable: "Nullable",
    colKeyRef: "Key / Reference",
    colTagComment: "Semantic tag & comment",
    indexesTitle: (count) => `B-Tree indexes (${count})`,
    idxPrimary: "Primary",
    idxUnique: "Unique",
    idxNonUnique: "Non-unique",
    fksTitle: (count) => `Foreign keys (${count})`,
    noFks: "No outgoing foreign keys on this table.",
    fkIndexed: "Indexed",
    fkUnindexed: "Unindexed FK",
    sampleRowsTitle: "Live sample rows (LIMIT 5)",
  },
  yaml: {
    loading: "Loading application.yml & rule matrix...",
    heading: "Active YAML configuration & live rule controls",
    subheadingPrefix: "Inspect ",
    subheadingMid: " and override any rule live via ",
    subheadingEnd:
      ". Switch back to Execution Lab to see the new policy take effect immediately.",
    engineEnabled: "Engine enabled",
    dryRunMode: "Dry-run mode",
    resetOverrides: (count) => `Reset overrides (${count})`,
    highlightingHint: "Highlighting keys from selected scenario",
    registeredRules: (count) => `Registered rules (${count})`,
    defaultFallback: "Default fallback:",
    colRuleId: "Rule ID",
    colSource: "Source",
    colCategory: "Category",
    colYamlMode: "YAML mode",
    colLiveMode: "Live mode",
  },
  playground: {
    heading: "Dry-run SQL evaluation & provably-safe rewriter",
    subheadingPrefix: "Test any SQL statement against live ",
    subheadingAnd: " and ",
    subheadingEnd: " without modifying PostgreSQL data.",
    sqlInput: "SQL input",
    evaluate: "Evaluate & preview rewrite",
    evaluating: "Evaluating...",
    emptyState:
      "Run an evaluation to see fail-closed guard decisions, schema-aware lints, and whether SafeSqlRewriter proved semantic equivalence.",
    allowed: "ALLOWED",
    blocked: (sqlState, rule) => `BLOCKED (${sqlState} / ${rule})`,
    rewritten: (list) => `Rewritten: ${list}`,
    unchanged: (reason) => `Unchanged (${reason})`,
    noRewriteReason: "no safe rewrite applicable",
    rewriterOutput: "Rewriter output",
    findingsTitle: (count) => `Findings (${count})`,
    noFindings: "No findings reported.",
    presets: [
      {
        label: "SELECT * expansion (attnum order)",
        sql: "SELECT c.*, o.total_cents FROM customers c JOIN orders o ON o.customer_id = c.id AND o.tenant_id = c.tenant_id WHERE c.tenant_id = 1",
      },
      {
        label: "NOT IN -> NOT EXISTS (both NOT NULL)",
        sql: "SELECT id, email FROM customers WHERE tenant_id = 1 AND id NOT IN (SELECT customer_id FROM orders WHERE tenant_id = 1)",
      },
      {
        label: "NOT IN refused (nullable ref_customer_id)",
        sql: "SELECT id, email FROM customers WHERE tenant_id = 1 AND id NOT IN (SELECT ref_customer_id FROM orders WHERE tenant_id = 1)",
      },
      {
        label: "OR chain -> IN (...)",
        sql: "SELECT order_id, total_cents FROM orders WHERE tenant_id = 1 AND (status = 'PAID' OR status = 'SHIPPED' OR status = 'PENDING')",
      },
      {
        label: "Write CTE ledger tamper (blocked)",
        sql: "WITH wiped AS (DELETE FROM ledger_entries WHERE id = 1 RETURNING *) SELECT * FROM wiped",
      },
    ],
  },
  scenarios: {},
};

/** Returns the UI dictionary for the requested locale. */
export function getDictionary(locale: Locale): Dictionary {
  return locale === "vi" ? VI : EN;
}
