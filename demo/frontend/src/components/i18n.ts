import type { AccessLayer, TenantContextChoice } from "./types";

export type Locale = "vi" | "en";

export interface ScenarioCopy {
  title: string;
  summary: string;
  withoutOptz: string;
}

export type IntentFilter = "layer" | "security" | "performance" | "nosql-ai";

export interface Dictionary {
  nav: {
    lab: string;
    schema: string;
    yaml: string;
    playground: string;
  };
  intro: {
    headline: string;
    subline: string;
    dismiss: string;
    tryLabel: string;
    tourIdor: string;
    tourNPlusOne: string;
    tourMongo: string;
  };
  intents: {
    byLayer: string;
    security: string;
    performance: string;
    nosqlAi: string;
  };
  inlineControl: {
    title: string;
    ruleModeLabel: string;
    rerunAfterChange: string;
    switchTenant2Cta: string;
    switchTenant1Cta: string;
    withoutLabel: string;
    withLabel: string;
    withBlockedSummary: (ms: number, rule: string, dbLabel: string) => string;
    withWarnSummary: (ms: number, count: number) => string;
    withCleanSummary: (ms: number, rows: number, isMongo: boolean) => string;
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
  intro: {
    headline: "Thử nhanh:",
    subline: "",
    dismiss: "Ẩn",
    tryLabel: "Thử nhanh:",
    tourIdor: "Anti-IDOR (PG)",
    tourNPlusOne: "N+1 (Hibernate)",
    tourMongo: "Anti-IDOR (Mongo)",
  },
  intents: {
    byLayer: "Theo tầng",
    security: "Bảo mật",
    performance: "Hiệu năng",
    nosqlAi: "NoSQL / AI",
  },
  inlineControl: {
    title: "Luật:",
    ruleModeLabel: "Luật:",
    rerunAfterChange: "Chạy lại",
    switchTenant2Cta: "Thử Tenant 2 →",
    switchTenant1Cta: "Về Tenant 1 →",
    withoutLabel: "Không có db-optz",
    withLabel: "Có db-optz",
    withBlockedSummary: (ms, rule, dbLabel) =>
      `Chặn trong ${ms} ms trước ${dbLabel} · 0 DB I/O (${rule})`,
    withWarnSummary: (ms, count) =>
      `Cho qua (${ms} ms) · ${count} cảnh báo + log SIEM`,
    withCleanSummary: (ms, rows, isMongo) =>
      `Hợp lệ (${ms} ms) · ${rows} ${isMongo ? "doc" : "dòng"}`,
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
    heading: "Phòng thực thi Polyglot",
    subheadingPrefix: "Chặn trực tiếp tại ",
    subheadingSuffix: " trước khi chạm DB.",
    scenariosTitle: (layerLabel) => `${layerLabel}`,
    executedJava: "Mã thực thi",
    runScenario: "Chạy",
    executing: "Đang chạy...",
    activeYaml: "YAML",
    openYaml: "Xem YAML",
    pgSchema: "Bảng PG",
    mongoSchema: "Collection",
    inspectDb: "Soi bảng",
    inspectMongo: "Soi collection",
    readyHeading: "Chọn kịch bản để chạy",
    readyBodyPrefix: "Nhấn ",
    readyBodyMid: " để chạy ",
    readyBodyEnd: ".",
    blockedBeforeDb: (code, rule, dbLabel) => `CHẶN trước ${dbLabel} (${code} · ${rule})`,
    allowedWithFindings: (count) => `Cho qua · ${count} cảnh báo`,
    allowedCleanly: "Cho qua sạch",
    opsIntercepted: (count, isMongo) => (isMongo ? `${count} lệnh` : `${count} SQL`),
    dryRunActive: "Dry-run",
    killSwitchOff: "OFF",
    stageEmitJdbc: "Gọi JDBC",
    stageEmitMongo: "Gọi Driver",
    stageCaptureJdbc: "Bắt SQL",
    stageCaptureMongo: "Terminal Gate",
    stagePassedAll: "Đạt chuẩn",
    stageAdvisory: (count) => `${count} cảnh báo`,
    stageNeverReached: "0 DB I/O",
    stageRowsReturned: (count, isMongo) =>
      isMongo ? `${count} doc` : `${count} dòng`,
    actualSqlTitle: (count, isMongo) =>
      isMongo ? `Lệnh MongoDB bị bắt (${count})` : `SQL bị bắt tại Proxy (${count})`,
    paramTypesOnly: "Chỉ kiểu tham số · 0 PII",
    bsonSafeMetadata: "Zero-literal BSON",
    paramsLabel: "Params:",
    metaLabel: "Meta:",
    tabFindings: (count) => `Cảnh báo (${count})`,
    tabAudit: (count) => `SIEM JSON (${count})`,
    tabRows: (count, isMongo) => (isMongo ? `Docs (${count})` : `Rows (${count})`),
    noFindings: "Không có cảnh báo.",
    noAudit: "Chưa có log SIEM.",
    blockedNoRows: "Đã chặn trước DB.",
    noPreviewRows: "Không có dữ liệu.",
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
      title: "HQL vòng lặp N+1",
      summary: "1 + 12 SELECT trong 1 transaction.",
      withoutOptz: "Bắn 1 + N query rời rạc → nghẽn Connection Pool.",
    },
    "hibernate-entity-pii": {
      title: "HQL đọc ngầm cột PII (cccd)",
      summary: "Hibernate tự SELECT cột cccd (@dboptz:pii).",
      withoutOptz: "Lộ cột số CCCD vào RAM/DTO không kiểm soát.",
    },
    "hibernate-ledger-tamper": {
      title: "HQL UPDATE sửa sổ cái",
      summary: "Ghi đè bảng @dboptz:append-only.",
      withoutOptz: "Ghi đè số dư ledger_entries = 0.",
    },
    "jpa-ignore-case-index": {
      title: "IgnoreCase phá B-Tree Index",
      summary: "Sinh upper(email) làm mất index.",
      withoutOptz: "Bỏ qua idx_customers_email → Seq Scan toàn bảng.",
    },
    "jpa-missing-tenant": {
      title: "JpaRepository thiếu tenant_id",
      summary: "findByStatus() không lọc tenant.",
      withoutOptz: "Rò rỉ đơn hàng của mọi tenant khác.",
    },
    "jpa-deep-pageable": {
      title: "Pageable OFFSET sâu (1200)",
      summary: "OFFSET 1200 vượt ngưỡng 1000.",
      withoutOptz: "Đọc bỏ 1.200 dòng mỗi trang (O(N)).",
    },
    "native-leftmost-prefix": {
      title: "Lệch cột đầu Composite Index",
      summary: "Lọc created_at bỏ qua cột category.",
      withoutOptz: "Vô hiệu index (category, created_at) → Seq Scan.",
    },
    "native-self-join-leak": {
      title: "Self-Join rò rỉ tenant (o2)",
      summary: "Chỉ lọc o1.tenant_id, bỏ hở o2.",
      withoutOptz: "Bản sao o2 kéo dữ liệu của tenant khác.",
    },
    "native-global-join-fk": {
      title: "Join @dboptz:global + FK thiếu Index",
      summary: "orders.customer_id chưa đánh index.",
      withoutOptz: "JOIN/DELETE cha quét toàn bảng orders.",
    },
    "native-ai-cartesian-dos": {
      title: "AI CROSS JOIN + repeat() DoS",
      summary: "Tích Đề-các + hàm khuếch đại RAM.",
      withoutOptz: "6,25 triệu tổ hợp + 5 MB/dòng gây sập DB.",
    },
    "jdbc-anti-idor": {
      title: "Anti-IDOR đọc chéo Tenant 2",
      summary: "Truyền tenant_id=2 khi đang ở Tenant 1.",
      withoutOptz: "Tenant 1 đọc trộm hồ sơ Tenant 2 (IDOR).",
    },
    "jdbc-implicit-cast": {
      title: "Ép kiểu ngầm Long → VARCHAR",
      summary: "setLong() vào cột phone VARCHAR.",
      withoutOptz: "Lỗi toán tử hoặc vô hiệu idx_customers_phone.",
    },
    "jdbc-tautology-delete": {
      title: "DELETE hằng đúng (1<2 AND NOT false)",
      summary: "WHERE luôn TRUE xóa toàn bảng.",
      withoutOptz: "Xóa sạch 2.500 dòng bảng big_events.",
    },
    "jdbc-multi-statement": {
      title: "Đa câu lệnh (SELECT 1; DROP TABLE)",
      summary: "Ghép 2 lệnh bằng dấu chấm phẩy.",
      withoutOptz: "Chạy DROP TABLE ledger_entries nối tiếp.",
    },
    "mongo-tautology-delete": {
      title: "deleteMany hằng đúng ($nor: [])",
      summary: "$or chứa $nor:[] luôn đúng.",
      withoutOptz: "Xóa trắng 2.000 doc trong audit_events.",
    },
    "mongo-server-js": {
      title: "Chặn JS phía server ($where)",
      summary: "find({ $where: ... }) trên MongoDB.",
      withoutOptz: "Mở NoSQL JS Injection & bỏ qua mọi index.",
    },
    "mongo-anti-idor": {
      title: "NoSQL Anti-IDOR (tenantId='2')",
      summary: "Đọc tenantId='2' khi đang ở Tenant 1.",
      withoutOptz: "Tenant 1 đọc trộm hồ sơ Tenant 2 trên MongoDB.",
    },
    "mongo-ai-sandbox-exfil": {
      title: "AI Exclusion Projection lộ apiSecret",
      summary: "{ passwordHash: 0 } làm lọt apiSecret.",
      withoutOptz: "LLM nhận trực tiếp khóa bí mật apiSecret.",
    },
    "mongo-regex-explain": {
      title: "$regex /i + skip(1200) + COLLSCAN",
      summary: "Regex không neo + skip sâu + Explain nền.",
      withoutOptz: "COLLSCAN toàn collection & vứt 1.200 doc đầu.",
    },
    "mongo-n-plus-one": {
      title: "Vòng lặp N+1 MongoDB (10x)",
      summary: "10 find().first() lặp cùng BSON shape.",
      withoutOptz: "10 round-trip thay vì 1 truy vấn $in.",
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
  intro: {
    headline: "Quick try:",
    subline: "",
    dismiss: "Hide",
    tryLabel: "Quick try:",
    tourIdor: "Anti-IDOR (PG)",
    tourNPlusOne: "N+1 (Hibernate)",
    tourMongo: "Anti-IDOR (Mongo)",
  },
  intents: {
    byLayer: "By Layer",
    security: "Security",
    performance: "Performance",
    nosqlAi: "NoSQL / AI",
  },
  inlineControl: {
    title: "Rule:",
    ruleModeLabel: "Rule:",
    rerunAfterChange: "Re-run",
    switchTenant2Cta: "Try Tenant 2 →",
    switchTenant1Cta: "Back to Tenant 1 →",
    withoutLabel: "Without db-optz",
    withLabel: "With db-optz",
    withBlockedSummary: (ms, rule, dbLabel) =>
      `Blocked in ${ms} ms before ${dbLabel} · 0 DB I/O (${rule})`,
    withWarnSummary: (ms, count) =>
      `Allowed (${ms} ms) · ${count} finding(s) + SIEM log`,
    withCleanSummary: (ms, rows, isMongo) =>
      `Verified (${ms} ms) · ${rows} ${isMongo ? "doc(s)" : "row(s)"}`,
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
  scenarios: {
    "hibernate-n-plus-one": {
      title: "HQL per-customer N+1 query loop",
      summary: "Loads 12 customers for tenant 1, then runs 12 per-customer HQL order queries inside one @Transactional.",
      withoutOptz: "Silently fires 1 + N sequential SELECTs inside one transaction; at 500 rows this causes 501 DB round-trips and pool exhaustion.",
    },
    "hibernate-entity-pii": {
      title: "Full Entity HQL reads hidden PII column",
      summary: "Hibernate selects every mapped column including sensitive cccd (@dboptz:pii) without explicit SQL.",
      withoutOptz: "Sensitive national ID (cccd) is fetched into JVM memory and serialized unknowingly, violating PCI-DSS / GDPR.",
    },
    "hibernate-ledger-tamper": {
      title: "HQL UPDATE on append-only ledger",
      summary: "HQL bulk UPDATE compiles to UPDATE ledger_entries SET amount_cents = 0.",
      withoutOptz: "PostgreSQL overwrites financial ledger_entries directly, breaking append-only accounting integrity.",
    },
    "jpa-ignore-case-index": {
      title: "Derived IgnoreCase breaks B-Tree index",
      summary: "findByTenantIdAndEmailIgnoreCase compiles to upper(email) = upper(?), defeating idx_customers_email.",
      withoutOptz: "Wrapping email in upper() destroys B-Tree SARGability, turning an index lookup into a full table Seq Scan.",
    },
    "jpa-missing-tenant": {
      title: "Derived method omits tenant_id",
      summary: "orderRepository.findByStatus(\"PAID\") forgets TenantId on a tenant-scoped table.",
      withoutOptz: "PostgreSQL returns PAID orders across ALL tenants (including Tenant 2) — a severe multi-tenant data breach.",
    },
    "jpa-deep-pageable": {
      title: "Pageable deep OFFSET pagination",
      summary: "PageRequest.of(120, 10) emits OFFSET 1200 LIMIT 10 (> large-offset: 1000).",
      withoutOptz: "PostgreSQL reads and discards 1,200 rows per page request — O(N) CPU and I/O degradation as pages deepen.",
    },
    "native-leftmost-prefix": {
      title: "Composite index leftmost-prefix skip + EXPLAIN",
      summary: "Filters only created_at against composite index (category, created_at).",
      withoutOptz: "Skipping leading column 'category' prevents B-Tree prefix search, forcing a full Sequential Scan.",
    },
    "native-self-join-leak": {
      title: "Self-join cross-tenant bypass attempt",
      summary: "Filters o1.tenant_id = :tid but joins o2 without tenant equality.",
      withoutOptz: "Naive regex checks see 'tenant_id = ?' and pass the query, allowing alias o2 to leak cross-tenant rows.",
    },
    "native-global-join-fk": {
      title: "Tenant + @dboptz:global join with unindexed FK",
      summary: "Joins tenant-scoped orders/customers with @dboptz:global plans while flagging unindexed orders.customer_id FK.",
      withoutOptz: "PostgreSQL does not auto-index foreign keys — parent deletes or joins scan the entire child orders table.",
    },
    "native-ai-cartesian-dos": {
      title: "AI Text-to-SQL Cartesian CROSS JOIN + repeat() DoS",
      summary: "Untrusted LLM query executes CROSS JOIN + memory-amplifying repeat().",
      withoutOptz: "Even with SELECT-only DB permissions, a 2,500 × 2,500 Cartesian product with 5 MB repeat() strings exhausts DB CPU/RAM.",
    },
    "jdbc-anti-idor": {
      title: "Runtime Anti-IDOR (OptzTenantContext) cross-tenant read",
      summary: "Valid WHERE tenant_id = ? structure, but binds 2L while authenticated as Tenant 1.",
      withoutOptz: "Static checks pass because WHERE tenant_id = ? is present — allowing Tenant 1 to read Tenant 2's private customer records (horizontal IDOR).",
    },
    "jdbc-implicit-cast": {
      title: "PreparedStatement implicit type cast (Long -> VARCHAR)",
      summary: "Binds BIGINT parameter to VARCHAR column customers.phone.",
      withoutOptz: "Type mismatch causes runtime operator failure or implicit coercion that disables idx_customers_phone in production.",
    },
    "jdbc-tautology-delete": {
      title: "Tautology DELETE WHERE id = -1 OR (1 < 2 AND NOT false)",
      summary: "Disguised full-table DELETE reduced to TRUE by constant-folding.",
      withoutOptz: "Bypasses naive missing-WHERE checks and permanently wipes all 2,500 rows in big_events.",
    },
    "jdbc-multi-statement": {
      title: "Multi-statement injection (SELECT 1; DROP TABLE)",
      summary: "Stacked statements separated by semicolon on raw Statement.",
      withoutOptz: "The trailing DROP TABLE ledger_entries executes inside the same JDBC call, destroying financial data.",
    },
    "mongo-tautology-delete": {
      title: "Tautological deleteMany ({ $or: [{status:'OLD'}, {$nor:[]}] })",
      summary: "Disguised full-collection wipe using $nor:[] inside $or.",
      withoutOptz: "MongoDB evaluates $nor:[] as TRUE, matching 100% of documents and wiping all 2,000 audit_events.",
    },
    "mongo-server-js": {
      title: "Server-side JS injection via $where",
      summary: "Executes $where JavaScript predicate on audit_events.",
      withoutOptz: "MongoDB runs JS per document, opening NoSQL code injection while bypassing every B-Tree index.",
    },
    "mongo-anti-idor": {
      title: "NoSQL Runtime Anti-IDOR (OptzTenantContext) cross-tenant find",
      summary: "Same OptzTenantContext guards both PostgreSQL and MongoDB against reading tenantId='2'.",
      withoutOptz: "Structural filter check passes because tenantId is present — leaking Tenant 2's External Tenant Corp profile.",
    },
    "mongo-ai-sandbox-exfil": {
      title: "AI Sandbox blocks exclusion projection ({ passwordHash: 0 })",
      summary: "Exclusion projection references denied field passwordHash and silently returns apiSecret.",
      withoutOptz: "MongoDB returns all unexcluded fields including sensitive apiSecret directly to the LLM/Agent.",
    },
    "mongo-regex-explain": {
      title: "Unanchored $regex + .skip(1200) + Async QUERY_PLANNER COLLSCAN",
      summary: "Case-insensitive /error_42/i regex + skip(1200) on unindexed payload.",
      withoutOptz: "Forces a full COLLSCAN evaluating regex on every doc and discarding the first 1,200 matches.",
    },
    "mongo-n-plus-one": {
      title: "MongoDB N+1 loop via MongoOperationTracker",
      summary: "10 repeated point lookups inside MongoOperationTracker.openScope() (threshold = 8).",
      withoutOptz: "10 sequential network round-trips instead of one batched { customerCode: { $in: [...] } } query.",
    },
  },
};

/** Returns the UI dictionary for the requested locale. */
export function getDictionary(locale: Locale): Dictionary {
  return locale === "vi" ? VI : EN;
}
