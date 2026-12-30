// MongoDB 7 seed script showcasing db-optz-mongo: multi-tenant collections, ESR indexes,
// PII/denied fields for AI Sandbox, and high-volume audit_events for async QUERY_PLANNER COLLSCAN.

const dbDemo = db.getSiblingDB("fintech_demo");

dbDemo.customer_profiles.drop();
dbDemo.audit_events.drop();
dbDemo.product_catalog.drop();

// 1. Multi-tenant customer profiles (includes sensitive passwordHash & apiSecret for AI Sandbox)
dbDemo.customer_profiles.insertMany([
  {
    tenantId: "1",
    customerCode: "CUST-001",
    fullName: "Nguyen Van An",
    email: "an@acme.vn",
    tier: "PRO",
    balanceCents: NumberLong(450000),
    passwordHash: "$2a$12$demoRedactedHash001",
    apiSecret: "sk_live_acme_001_redacted",
    tags: ["vip", "fintech"],
    createdAt: new Date("2026-01-10T08:00:00Z")
  },
  {
    tenantId: "1",
    customerCode: "CUST-002",
    fullName: "Tran Thi Binh",
    email: "binh@acme.vn",
    tier: "PRO",
    balanceCents: NumberLong(290000),
    passwordHash: "$2a$12$demoRedactedHash002",
    apiSecret: "sk_live_acme_002_redacted",
    tags: ["saas"],
    createdAt: new Date("2026-01-12T09:30:00Z")
  },
  {
    tenantId: "1",
    customerCode: "CUST-003",
    fullName: "Le Minh Cuong",
    email: "cuong@acme.vn",
    tier: "ENTERPRISE",
    balanceCents: NumberLong(1250000),
    passwordHash: "$2a$12$demoRedactedHash003",
    apiSecret: "sk_live_acme_003_redacted",
    tags: ["enterprise", "priority"],
    createdAt: new Date("2026-01-15T11:15:00Z")
  },
  {
    tenantId: "1",
    customerCode: "CUST-004",
    fullName: "Pham Gia Dung",
    email: "dung@acme.vn",
    tier: "FREE",
    balanceCents: NumberLong(50000),
    passwordHash: "$2a$12$demoRedactedHash004",
    apiSecret: "sk_live_acme_004_redacted",
    tags: ["trial"],
    createdAt: new Date("2026-01-18T14:00:00Z")
  },
  {
    tenantId: "1",
    customerCode: "CUST-005",
    fullName: "Hoang Yen Em",
    email: "em@acme.vn",
    tier: "PRO",
    balanceCents: NumberLong(310000),
    passwordHash: "$2a$12$demoRedactedHash005",
    apiSecret: "sk_live_acme_005_redacted",
    tags: ["saas", "billing"],
    createdAt: new Date("2026-01-20T16:45:00Z")
  },
  {
    tenantId: "1",
    customerCode: "CUST-006",
    fullName: "Vu Quoc Phong",
    email: "phong@acme.vn",
    tier: "PRO",
    balanceCents: NumberLong(420000),
    passwordHash: "$2a$12$demoRedactedHash006",
    apiSecret: "sk_live_acme_006_redacted",
    tags: ["fintech"],
    createdAt: new Date("2026-01-22T07:20:00Z")
  },
  {
    tenantId: "1",
    customerCode: "CUST-007",
    fullName: "Dang Thu Ha",
    email: "ha@acme.vn",
    tier: "ENTERPRISE",
    balanceCents: NumberLong(980000),
    passwordHash: "$2a$12$demoRedactedHash007",
    apiSecret: "sk_live_acme_007_redacted",
    tags: ["enterprise"],
    createdAt: new Date("2026-01-25T10:10:00Z")
  },
  {
    tenantId: "1",
    customerCode: "CUST-008",
    fullName: "Bui Anh Khoa",
    email: "khoa@acme.vn",
    tier: "FREE",
    balanceCents: NumberLong(15000),
    passwordHash: "$2a$12$demoRedactedHash008",
    apiSecret: "sk_live_acme_008_redacted",
    tags: ["trial"],
    createdAt: new Date("2026-01-28T13:50:00Z")
  },
  {
    tenantId: "1",
    customerCode: "CUST-009",
    fullName: "Do Thanh Lan",
    email: "lan@acme.vn",
    tier: "PRO",
    balanceCents: NumberLong(610000),
    passwordHash: "$2a$12$demoRedactedHash009",
    apiSecret: "sk_live_acme_009_redacted",
    tags: ["vip"],
    createdAt: new Date("2026-02-01T09:05:00Z")
  },
  {
    tenantId: "1",
    customerCode: "CUST-010",
    fullName: "Ngo Duc Minh",
    email: "minh@acme.vn",
    tier: "PRO",
    balanceCents: NumberLong(540000),
    passwordHash: "$2a$12$demoRedactedHash010",
    apiSecret: "sk_live_acme_010_redacted",
    tags: ["billing"],
    createdAt: new Date("2026-02-03T15:30:00Z")
  },
  {
    tenantId: "2",
    customerCode: "EXT-901",
    fullName: "External Tenant Corp",
    email: "ext@other.io",
    tier: "ENTERPRISE",
    balanceCents: NumberLong(9900000),
    passwordHash: "$2a$12$demoRedactedHash901",
    apiSecret: "sk_live_external_901_redacted",
    tags: ["external", "confidential"],
    createdAt: new Date("2026-02-05T12:00:00Z")
  }
]);

// ESR Compound Index (Equality: tenantId -> Sort: createdAt -> Range: balanceCents)
dbDemo.customer_profiles.createIndex(
  { tenantId: 1, createdAt: -1, balanceCents: 1 },
  { name: "idx_profiles_esr_tenant_created_balance" }
);
dbDemo.customer_profiles.createIndex(
  { tenantId: 1, customerCode: 1 },
  { name: "idx_profiles_tenant_code", unique: true }
);

// 2. Global product catalog (exempt from tenant isolation)
dbDemo.product_catalog.insertMany([
  { sku: "PLAN-FREE", name: "Starter Free", monthlyCents: NumberLong(0), active: true },
  { sku: "PLAN-PRO", name: "Business Pro", monthlyCents: NumberLong(4900), active: true },
  { sku: "PLAN-ENT", name: "Enterprise Dedicated", monthlyCents: NumberLong(29900), active: true }
]);
dbDemo.product_catalog.createIndex({ sku: 1 }, { name: "idx_catalog_sku", unique: true });

// 3. High-volume telemetry audit_events (2,000 docs; intentionally NO index on payload for COLLSCAN explain)
const events = [];
const baseTime = new Date("2026-02-01T00:00:00Z").getTime();
for (let i = 1; i <= 2000; i++) {
  events.push({
    eventId: "EVT-" + String(i).padStart(5, "0"),
    category: "svc_" + (i % 8),
    status: i % 15 === 0 ? "ERROR" : "OK",
    payload: (i % 25 === 0 ? "timeout_error_42_gateway_" : "normal_tx_payload_") + i,
    tags: ["k8s", "region-" + (i % 3), "shard-" + (i % 4)],
    createdAt: new Date(baseTime - i * 60000)
  });
}
dbDemo.audit_events.insertMany(events);
dbDemo.audit_events.createIndex(
  { category: 1, createdAt: -1 },
  { name: "idx_audit_category_created" }
);
