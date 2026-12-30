import type { AccessLayer, TenantContextChoice } from "./types";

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
  tenantContext: {
    label: string;
    hint: string;
    badge: string;
    options: Record<TenantContextChoice, string>;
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
    mongoSchema: string;
    inspectDb: string;
    inspectMongo: string;
    readyHeading: string;
    readyBodyPrefix: string;
    readyBodyMid: string;
    readyBodyEnd: string;
    blockedBeforeDb: (code: string, rule: string, dbLabel: string) => string;
    allowedWithFindings: (count: number) => string;
    allowedCleanly: string;
    opsIntercepted: (count: number, isMongo: boolean) => string;
    dryRunActive: string;
    killSwitchOff: string;
    stageEmitJdbc: string;
    stageEmitMongo: string;
    stageCaptureJdbc: string;
    stageCaptureMongo: string;
    stagePassedAll: string;
    stageAdvisory: (count: number) => string;
    stageNeverReached: string;
    stageRowsReturned: (count: number, isMongo: boolean) => string;
    actualSqlTitle: (count: number, isMongo: boolean) => string;
    paramTypesOnly: string;
    bsonSafeMetadata: string;
    paramsLabel: string;
    metaLabel: string;
    tabFindings: (count: number) => string;
    tabAudit: (count: number) => string;
    tabRows: (count: number, isMongo: boolean) => string;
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
    enginePg: (count: number) => string;
    engineMongo: (count: number) => string;
    tablesTitle: (count: number) => string;
    collectionsTitle: (count: number) => string;
    rowsSuffix: string;
    docsSuffix: string;
    summaryCounts: (cols: number, idx: number, fks: number, rows: string) => string;
    mongoSummaryCounts: (fields: number, idx: number, docs: string) => string;
    columnsTitle: string;
    colName: string;
    colType: string;
    colNullable: string;
    colKeyRef: string;
    colTagComment: string;
    indexesTitle: (count: number) => string;
    mongoIndexesTitle: (count: number) => string;
    idxPrimary: string;
    idxUnique: string;
    idxNonUnique: string;
    fksTitle: (count: number) => string;
    noFks: string;
    fkIndexed: string;
    fkUnindexed: string;
    sampleRowsTitle: string;
    sampleDocsTitle: string;
    mongoUnavailable: string;
    mongoFieldsTitle: string;
    mongoDeniedAiTitle: string;
    mongoNoDeniedAi: string;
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
    filterAll: string;
    filterPg: string;
    filterMongo: string;
    colRuleId: string;
    colEngine: string;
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
    schema: "Lược đồ PG & Mongo",
    yaml: "Cấu hình YAML & Luật",
    playground: "SQL Playground",
  },
  metrics: {
    allowed: "Cho qua",
    blocked: "Đã chặn",
    seqScans: "Scan / COLLSCAN",
    cache: "Cache",
    refreshAria: "Làm mới thông số và siêu dữ liệu",
    backendError:
      "Không thể kết nối backend ở cổng :8080. Hãy khởi chạy bằng lệnh docker compose up --build.",
    runFailed: (id) => `Không thể thực thi kịch bản ${id}.`,
  },
  tenantContext: {
    label: "OptzTenantContext (Anti-IDOR):",
    hint: "Đổi ngữ cảnh xác thực luồng để kiểm chứng Anti-IDOR trực tiếp trên cả PostgreSQL lẫn MongoDB",
    badge: "Anti-IDOR động",
    options: {
      "1": "Tenant 1 (Acme)",
      "2": "Tenant 2 (External)",
      off: "Tắt ngữ cảnh",
    },
  },
  layers: {
    hibernate: { label: "Hibernate ORM", detail: "EntityManager / HQL / Vòng lặp N+1" },
    "spring-jpa": { label: "Spring Data JPA", detail: "JpaRepository / IgnoreCase / Pageable" },
    "native-sql": { label: "Native SQL", detail: "@Query / AI Sandbox / BFS" },
    jdbc: { label: "Raw JDBC", detail: "PreparedStatement / Anti-IDOR" },
    mongodb: { label: "MongoDB 7", detail: "SmartMongoClientProxy / BSON / ESR" },
  },
  lab: {
    heading: "Chặn và phân tích truy vấn đa mô hình (PostgreSQL 16 + MongoDB 7)",
    subheadingPrefix:
      "Chọn tầng truy cập SQL hoặc NoSQL, đổi ngữ cảnh Anti-IDOR và quan sát từng thao tác đi qua ",
    subheadingSuffix: ".",
    scenariosTitle: (layerLabel) => `Kịch bản ${layerLabel}`,
    executedJava: "Mã Java được thực thi",
    runScenario: "Chạy kịch bản",
    executing: "Đang chạy...",
    activeYaml: "Cấu hình YAML áp dụng",
    openYaml: "Mở YAML",
    pgSchema: "Đối tượng PostgreSQL",
    mongoSchema: "Collection MongoDB",
    inspectDb: "Soi bảng PG",
    inspectMongo: "Soi Collection",
    readyHeading: "Sẵn sàng ghi nhận luồng thực thi Polyglot trực tiếp",
    readyBodyPrefix: "Nhấn ",
    readyBodyMid: " để chạy kịch bản ",
    readyBodyEnd:
      " trên cơ sở dữ liệu thật. Màn hình sẽ hiển thị chính xác truy vấn SQL hoặc MQL bị bắt, siêu dữ liệu an toàn (không lộ literal), quyết định chặn Fail-Closed và bản ghi kiểm toán SIEM.",
    blockedBeforeDb: (code, rule, dbLabel) => `Đã chặn trước khi tới ${dbLabel} (${code} / ${rule})`,
    allowedWithFindings: (count) => `Cho qua kèm ${count} phát hiện cảnh báo`,
    allowedCleanly: "Cho qua sạch, không có vi phạm",
    opsIntercepted: (count, isMongo) =>
      isMongo ? `${count} lệnh MongoDB bị bắt` : `${count} câu SQL bị bắt`,
    dryRunActive: "Chế độ Dry-run đang bật",
    killSwitchOff: "Kill-switch đang TẮT",
    stageEmitJdbc: "Phát lời gọi JDBC",
    stageEmitMongo: "Phát lệnh Driver 5.x",
    stageCaptureJdbc: "Bắt SQL & ParamTypes",
    stageCaptureMongo: "Chặn tại Terminal Gate",
    stagePassedAll: "Vượt qua toàn bộ luật",
    stageAdvisory: (count) => `${count} cảnh báo tư vấn`,
    stageNeverReached: "Chưa chạm DB (0 I/O)",
    stageRowsReturned: (count, isMongo) =>
      isMongo ? `Trả về ${count} tài liệu` : `Trả về ${count} dòng`,
    actualSqlTitle: (count, isMongo) =>
      isMongo
        ? `Thao tác MQL bị bắt tại SmartMongoClientProxy (${count})`
        : `Câu SQL thực tế bị bắt tại JDBC Proxy (${count})`,
    paramTypesOnly: "Chỉ ghi nhận kiểu tham số (tuyệt đối không lộ dữ liệu thật)",
    bsonSafeMetadata: "Chỉ ghi nhận siêu dữ liệu cấu trúc (zero-literal fingerprinting)",
    paramsLabel: "Kiểu tham số:",
    metaLabel: "Ngữ cảnh BSON:",
    tabFindings: (count) => `Phát hiện (${count})`,
    tabAudit: (count) => `SIEM Audit JSON không lộ dữ liệu (${count})`,
    tabRows: (count, isMongo) =>
      isMongo ? `Tài liệu trả về (${count})` : `Dữ liệu trả về (${count})`,
    noFindings:
      "Không phát sinh cảnh báo nào ở lần chạy này. Hãy thử đổi chế độ luật ở tab Cấu hình YAML & Luật hoặc đổi Tenant Context rồi chạy lại.",
    noAudit: "Chưa có bản ghi kiểm toán SIEM cho lần chạy này.",
    blockedNoRows: "Truy vấn đã bị chặn Fail-Closed trước khi chạm cơ sở dữ liệu.",
    noPreviewRows: "Không có dữ liệu xem trước.",
  },
  schema: {
    loading: "Đang đọc siêu dữ liệu trực tiếp từ PostgreSQL pg_catalog và MongoDB 7...",
    heading: "Lược đồ Polyglot sống: PostgreSQL 16 & MongoDB 7",
    subheadingPrefix: "Truy vấn trực tiếp từ ",
    subheadingAnd: " và ",
    enginePg: (count) => `PostgreSQL 16 (${count} bảng)`,
    engineMongo: (count) => `MongoDB 7 (${count} collection)`,
    tablesTitle: (count) => `Danh sách bảng PostgreSQL (${count})`,
    collectionsTitle: (count) => `Danh sách Collection MongoDB (${count})`,
    rowsSuffix: "dòng",
    docsSuffix: "tài liệu",
    summaryCounts: (cols, idx, fks, rows) =>
      `${cols} cột · ${idx} chỉ mục · ${fks} khóa ngoại · ~${rows} dòng`,
    mongoSummaryCounts: (fields, idx, docs) =>
      `${fields} trường · ${idx} chỉ mục · ~${docs} tài liệu`,
    columnsTitle: "Danh sách cột trong bảng",
    colName: "Tên cột",
    colType: "Kiểu PostgreSQL",
    colNullable: "Cho phép NULL",
    colKeyRef: "Khóa / Tham chiếu",
    colTagComment: "Thẻ ngữ nghĩa & chú thích",
    indexesTitle: (count) => `Chỉ mục B-Tree (${count})`,
    mongoIndexesTitle: (count) => `Chỉ mục MongoDB / ESR (${count})`,
    idxPrimary: "Khóa chính",
    idxUnique: "Duy nhất",
    idxNonUnique: "Thường",
    fksTitle: (count) => `Khóa ngoại (${count})`,
    noFks: "Bảng này không có khóa ngoại đi ra.",
    fkIndexed: "Đã có Index",
    fkUnindexed: "Chưa có Index (FK)",
    sampleRowsTitle: "Dữ liệu mẫu trực tiếp (LIMIT 5)",
    sampleDocsTitle: "Tài liệu mẫu trực tiếp (đã ẩn PII, LIMIT 5)",
    mongoUnavailable:
      "Không thể kết nối MongoDB 7. Hãy chạy docker compose up --build trong thư mục demo/ để bật đủ PostgreSQL + MongoDB.",
    mongoFieldsTitle: "Các trường quan sát được trong tài liệu",
    mongoDeniedAiTitle: "Trường cấm đọc bởi AI Sandbox (denied-fields)",
    mongoNoDeniedAi: "Không có trường nhạy cảm bị chặn riêng trên collection này.",
  },
  yaml: {
    loading: "Đang tải application.yml và ma trận luật hợp nhất SQL + MongoDB...",
    heading: "Cấu hình application.yml & Mặt phẳng Điều khiển hợp nhất (SQL + MongoDB)",
    subheadingPrefix: "Xem nguyên văn ",
    subheadingMid: " và thay đổi chế độ từng luật PostgreSQL hoặc MongoDB trực tiếp qua ",
    subheadingEnd:
      " (/actuator/dboptz). Mọi thay đổi có hiệu lực ngay lập tức trên cả hai động cơ CSDL mà không cần khởi động lại.",
    engineEnabled: "Bật engine (Kill-Switch)",
    dryRunMode: "Chế độ Dry-run",
    resetOverrides: (count) => `Khôi phục mặc định (${count})`,
    highlightingHint: "Đang tô sáng các khóa liên quan tới kịch bản vừa chọn",
    registeredRules: (count) => `Các luật đang đăng ký (${count})`,
    defaultFallback: "Mặc định toàn cục:",
    filterAll: "Tất cả",
    filterPg: "PostgreSQL",
    filterMongo: "MongoDB",
    colRuleId: "Mã luật",
    colEngine: "CSDL",
    colSource: "Nguồn / Pack",
    colCategory: "Nhóm",
    colYamlMode: "Chế độ YAML",
    colLiveMode: "Chế độ trực tiếp",
  },
  playground: {
    heading: "Thử nghiệm RuleEngine, Anti-IDOR & Bộ viết lại SQL an toàn (SafeSqlRewriter)",
    subheadingPrefix: "Nhập bất kỳ câu SQL nào để đánh giá thử với ",
    subheadingAnd: " và ",
    subheadingEnd: " kèm ngữ cảnh OptzTenantContext đang chọn (không làm thay đổi dữ liệu trong DB).",
    sqlInput: "Câu lệnh SQL đầu vào",
    evaluate: "Đánh giá & xem trước Rewrite",
    evaluating: "Đang phân tích...",
    emptyState:
      "Nhấn nút đánh giá để xem quyết định chặn Fail-Closed, kiểm tra Anti-IDOR theo Tenant Context hiện tại, cảnh báo theo schema thật và kết quả viết lại SQL an toàn ngữ nghĩa.",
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
        label: "Anti-IDOR: đọc tenant_id = 2 khi đang đăng nhập Tenant 1",
        sql: "SELECT id, full_name, email FROM customers WHERE tenant_id = 2",
      },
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
      {
        label: "AI Sandbox: chặn CROSS JOIN + repeat() DoS",
        sql: "SELECT e1.id, repeat('X', 5000000) FROM big_events e1 CROSS JOIN big_events e2 LIMIT 5",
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
        "Lập trình viên chỉ viết HQL trên CustomerEntity mà không gõ SQL. Hibernate tự SELECT cả cột cccd (@dboptz:pii) và bị bắt tự động.",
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
      title: "Nối bảng Tenant với @dboptz:global & Khóa ngoại thiếu Index",
      summary:
        "Nối orders + customers (tenant-scoped) với plans (@dboptz:global). Vượt qua kiểm tra tenant, đồng thời cảnh báo orders.customer_id thiếu FK index.",
    },
    "native-ai-cartesian-dos": {
      title: "AI Text-to-SQL: Chặn tích Đề-các CROSS JOIN & hàm repeat() DoS",
      summary:
        "Mô phỏng truy vấn do LLM tự sinh dùng CROSS JOIN (2.500 × 2.500 dòng) kèm repeat() phình RAM. Bị chặn ngay bởi GUARD_COMPLEXITY_BUDGET và cảnh báo GUARD_AI_SANDBOX.",
    },
    "jdbc-anti-idor": {
      title: "Runtime Anti-IDOR (OptzTenantContext): Chặn vượt quyền Tenant 2",
      summary:
        "Câu SQL có cấu trúc WHERE tenant_id = ? hợp lệ, nhưng truyền tham số 2L trong khi luồng đang mang ngữ cảnh Tenant 1. Thử đổi Tenant Context sang Tenant 2 rồi chạy lại!",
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
    "mongo-tautology-delete": {
      title: "Xóa toàn collection ngụy trang hằng đúng ($or + $nor: [])",
      summary:
        "Gửi deleteMany với nhánh $nor: [] luôn đúng bên trong $or. Bộ phân tích BSON rút gọn thành hằng đúng và chặn Fail-Closed trước khi gửi wire protocol.",
    },
    "mongo-server-js": {
      title: "Chặn thực thi JavaScript phía server ($where Injection)",
      summary:
        "Gọi find({ $where: \"this.status === 'ERROR'\" }) trên audit_events. Bị chặn tức thì bởi MONGO_GUARD_NO_SERVER_JS tại Terminal Gate.",
    },
    "mongo-anti-idor": {
      title: "NoSQL Anti-IDOR (OptzTenantContext): Đọc chéo tenantId = '2'",
      summary:
        "Cùng 1 OptzTenantContext bảo vệ cả PostgreSQL lẫn MongoDB! Khi đang ở Tenant 1 → CHẶN tại chỗ (0 byte PII ra log). Đổi lên Tenant 2 → CHO QUA!",
    },
    "mongo-ai-sandbox-exfil": {
      title: "AI Sandbox chặn Exclusion Projection ({ passwordHash: 0 }) lộ apiSecret",
      summary:
        "Truy vấn AI dùng exclusion projection vừa chạm trường cấm passwordHash vừa âm thầm lộ trường nhạy cảm apiSecret. Bị chặn cứng bởi MONGO_GUARD_AI_SANDBOX.",
    },
    "mongo-regex-explain": {
      title: "$regex không neo /i + .skip(1200) + Async QUERY_PLANNER COLLSCAN",
      summary:
        "Lọc payload theo /error_42/i kèm skip(1200) trên trường chưa đánh index. Bắt đồng thời MONGO_LINT_UNANCHORED_REGEX, MONGO_LINT_LARGE_SKIP và đẩy async EXPLAIN phát hiện COLLSCAN.",
    },
    "mongo-n-plus-one": {
      title: "Phát hiện vòng lặp N+1 MongoDB qua MongoOperationTracker",
      summary:
        "Lặp 10 truy vấn find({ tenantId, customerCode }) cùng dấu vân tay hình dạng BSON trong 1 scope (ngưỡng = 8). Kích hoạt MONGO_LINT_N_PLUS_ONE.",
    },
  },
};

const EN: Dictionary = {
  nav: {
    lab: "Execution Lab",
    schema: "PG & Mongo Schema",
    yaml: "YAML & Live Rules",
    playground: "SQL Playground",
  },
  metrics: {
    allowed: "Allowed",
    blocked: "Blocked",
    seqScans: "Scans / COLLSCAN",
    cache: "Cache",
    refreshAria: "Refresh telemetry and metadata",
    backendError:
      "Cannot reach backend service on :8080. Start the stack with docker compose up --build.",
    runFailed: (id) => `Failed to execute scenario ${id}.`,
  },
  tenantContext: {
    label: "OptzTenantContext (Anti-IDOR):",
    hint: "Switch the authenticated thread tenant to test runtime Anti-IDOR live across both PostgreSQL & MongoDB",
    badge: "Live Anti-IDOR",
    options: {
      "1": "Tenant 1 (Acme)",
      "2": "Tenant 2 (External)",
      off: "Context OFF",
    },
  },
  layers: {
    hibernate: { label: "Hibernate ORM", detail: "EntityManager / HQL / N+1 Loop" },
    "spring-jpa": { label: "Spring Data JPA", detail: "JpaRepository / IgnoreCase / Pageable" },
    "native-sql": { label: "Native SQL", detail: "@Query / AI Sandbox / BFS" },
    jdbc: { label: "Raw JDBC", detail: "PreparedStatement / Anti-IDOR" },
    mongodb: { label: "MongoDB 7", detail: "SmartMongoClientProxy / BSON / ESR" },
  },
  lab: {
    heading: "Intercept live polyglot queries across PostgreSQL 16 and MongoDB 7",
    subheadingPrefix:
      "Select a SQL or NoSQL access layer, toggle the live Anti-IDOR tenant context, and inspect every operation passing through ",
    subheadingSuffix: ".",
    scenariosTitle: (layerLabel) => `${layerLabel} scenarios`,
    executedJava: "Executed Java code",
    runScenario: "Run scenario",
    executing: "Executing...",
    activeYaml: "Active YAML config",
    openYaml: "Open YAML",
    pgSchema: "PostgreSQL schema",
    mongoSchema: "MongoDB collection",
    inspectDb: "Inspect PG table",
    inspectMongo: "Inspect collection",
    readyHeading: "Ready to trace live polyglot execution",
    readyBodyPrefix: "Click ",
    readyBodyMid: " to execute ",
    readyBodyEnd:
      " against live PostgreSQL 16 or MongoDB 7. The workbench displays the exact SQL/MQL captured, zero-literal metadata, fail-closed guard decisions, and SIEM audit records.",
    blockedBeforeDb: (code, rule, dbLabel) => `Blocked before ${dbLabel} (${code} / ${rule})`,
    allowedWithFindings: (count) => `Allowed with ${count} finding(s)`,
    allowedCleanly: "Allowed cleanly",
    opsIntercepted: (count, isMongo) =>
      isMongo ? `${count} MongoDB op(s) intercepted` : `${count} SQL intercepted`,
    dryRunActive: "Dry-run active",
    killSwitchOff: "Kill-switch OFF",
    stageEmitJdbc: "Emits JDBC call",
    stageEmitMongo: "Emits Driver 5.x op",
    stageCaptureJdbc: "Captures SQL & ParamTypes",
    stageCaptureMongo: "Evaluates at Terminal Gate",
    stagePassedAll: "Passed all rules",
    stageAdvisory: (count) => `${count} advisory finding(s)`,
    stageNeverReached: "Never reached (0 DB I/O)",
    stageRowsReturned: (count, isMongo) =>
      isMongo ? `${count} doc(s) returned` : `${count} row(s) returned`,
    actualSqlTitle: (count, isMongo) =>
      isMongo
        ? `Actual MongoDB operations intercepted at SmartMongoClientProxy (${count})`
        : `Actual SQL intercepted at JDBC proxy (${count})`,
    paramTypesOnly: "Parameter types only (zero literal values)",
    bsonSafeMetadata: "Structural metadata only (zero-literal BSON fingerprint)",
    paramsLabel: "Params:",
    metaLabel: "BSON context:",
    tabFindings: (count) => `Findings (${count})`,
    tabAudit: (count) => `Zero-literal SIEM JSON (${count})`,
    tabRows: (count, isMongo) =>
      isMongo ? `Returned docs (${count})` : `Returned rows (${count})`,
    noFindings:
      "No findings emitted for this execution. Try changing a rule mode in YAML & Live Rules or toggling Tenant Context and re-running.",
    noAudit: "No SIEM audit lines recorded for this execution.",
    blockedNoRows: "Operation was blocked fail-closed before reaching the database.",
    noPreviewRows: "No preview records returned.",
  },
  schema: {
    loading: "Loading live schema metadata from PostgreSQL pg_catalog and MongoDB 7...",
    heading: "Live polyglot schema: PostgreSQL 16 & MongoDB 7",
    subheadingPrefix: "Introspected directly from ",
    subheadingAnd: ", and ",
    enginePg: (count) => `PostgreSQL 16 (${count} tables)`,
    engineMongo: (count) => `MongoDB 7 (${count} collections)`,
    tablesTitle: (count) => `PostgreSQL tables (${count})`,
    collectionsTitle: (count) => `MongoDB collections (${count})`,
    rowsSuffix: "rows",
    docsSuffix: "docs",
    summaryCounts: (cols, idx, fks, rows) =>
      `${cols} columns · ${idx} indexes · ${fks} foreign key(s) · ~${rows} rows`,
    mongoSummaryCounts: (fields, idx, docs) =>
      `${fields} fields · ${idx} indexes · ~${docs} documents`,
    columnsTitle: "Columns",
    colName: "Column",
    colType: "PostgreSQL type",
    colNullable: "Nullable",
    colKeyRef: "Key / Reference",
    colTagComment: "Semantic tag & comment",
    indexesTitle: (count) => `B-Tree indexes (${count})`,
    mongoIndexesTitle: (count) => `MongoDB / ESR indexes (${count})`,
    idxPrimary: "Primary",
    idxUnique: "Unique",
    idxNonUnique: "Non-unique",
    fksTitle: (count) => `Foreign keys (${count})`,
    noFks: "No outgoing foreign keys on this table.",
    fkIndexed: "Indexed",
    fkUnindexed: "Unindexed FK",
    sampleRowsTitle: "Live sample rows (LIMIT 5)",
    sampleDocsTitle: "Live sample documents (PII redacted, LIMIT 5)",
    mongoUnavailable:
      "MongoDB 7 is unreachable. Start the full polyglot stack with docker compose up --build in demo/.",
    mongoFieldsTitle: "Observed document fields",
    mongoDeniedAiTitle: "AI Sandbox denied fields (denied-fields)",
    mongoNoDeniedAi: "No collection-specific sensitive fields denied.",
  },
  yaml: {
    loading: "Loading application.yml & unified SQL + MongoDB rule matrix...",
    heading: "Active YAML configuration & unified Control Plane (SQL + MongoDB)",
    subheadingPrefix: "Inspect ",
    subheadingMid: " and override any PostgreSQL or MongoDB rule live via ",
    subheadingEnd:
      " (/actuator/dboptz). Every change applies immediately across both database engines with zero restart.",
    engineEnabled: "Engine enabled (Kill-Switch)",
    dryRunMode: "Dry-run mode",
    resetOverrides: (count) => `Reset overrides (${count})`,
    highlightingHint: "Highlighting keys from selected scenario",
    registeredRules: (count) => `Registered rules (${count})`,
    defaultFallback: "Default fallback:",
    filterAll: "All",
    filterPg: "PostgreSQL",
    filterMongo: "MongoDB",
    colRuleId: "Rule ID",
    colEngine: "Engine",
    colSource: "Source",
    colCategory: "Category",
    colYamlMode: "YAML mode",
    colLiveMode: "Live mode",
  },
  playground: {
    heading: "Dry-run SQL evaluation, Anti-IDOR & provably-safe rewriter",
    subheadingPrefix: "Test any SQL statement against live ",
    subheadingAnd: " and ",
    subheadingEnd: " using the active OptzTenantContext without modifying PostgreSQL data.",
    sqlInput: "SQL input",
    evaluate: "Evaluate & preview rewrite",
    evaluating: "Evaluating...",
    emptyState:
      "Run an evaluation to see fail-closed guard decisions, runtime Anti-IDOR matching against your active Tenant Context, schema-aware lints, and SafeSqlRewriter output.",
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
        label: "Anti-IDOR: query tenant_id = 2 while logged in as Tenant 1",
        sql: "SELECT id, full_name, email FROM customers WHERE tenant_id = 2",
      },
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
      {
        label: "AI Sandbox: Cartesian CROSS JOIN + repeat() DoS (blocked)",
        sql: "SELECT e1.id, repeat('X', 5000000) FROM big_events e1 CROSS JOIN big_events e2 LIMIT 5",
      },
    ],
  },
  scenarios: {},
};

/** Returns the UI dictionary for the requested locale. */
export function getDictionary(locale: Locale): Dictionary {
  return locale === "vi" ? VI : EN;
}
