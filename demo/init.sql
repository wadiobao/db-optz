-- PostgreSQL 16 schema showcasing sql-optz semantic tags, B-Tree indexes, FKs, and multi-tenant isolation

CREATE TABLE plans (
    code VARCHAR(32) PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    monthly_cents BIGINT NOT NULL
);

COMMENT ON TABLE plans IS 'Shared SaaS subscription plans @sqloptz:global';

CREATE TABLE customers (
    id BIGSERIAL PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    full_name VARCHAR(120) NOT NULL,
    email VARCHAR(180) NOT NULL,
    phone VARCHAR(32) NOT NULL,
    cccd VARCHAR(32) NOT NULL,
    plan_code VARCHAR(32) NOT NULL REFERENCES plans(code),
    created_at TIMESTAMP NOT NULL DEFAULT NOW()
);

COMMENT ON TABLE customers IS 'Multi-tenant customer directory @sqloptz:tenant-scoped(tenant_id)';
COMMENT ON COLUMN customers.cccd IS 'National ID / sensitive PII @sqloptz:pii';
COMMENT ON COLUMN customers.phone IS 'Phone number stored as VARCHAR to demonstrate JDBC implicit cast checks';

CREATE INDEX idx_customers_email ON customers (email);
CREATE INDEX idx_customers_phone ON customers (phone);
CREATE INDEX idx_customers_tenant_plan ON customers (tenant_id, plan_code);

CREATE TABLE orders (
    order_id BIGSERIAL PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    customer_id BIGINT NOT NULL REFERENCES customers(id),
    ref_customer_id BIGINT,
    status VARCHAR(32) NOT NULL,
    total_cents BIGINT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT NOW()
);

-- Intentionally NO index on orders(customer_id) so LINT_UNINDEXED_FOREIGN_KEY fires on JOIN / parent DELETE
COMMENT ON TABLE orders IS 'Multi-tenant customer orders @sqloptz:tenant-scoped(tenant_id)';
COMMENT ON COLUMN orders.ref_customer_id IS 'Nullable reference column used to demonstrate SafeSqlRewriter 3VL NOT IN guard';

CREATE INDEX idx_orders_tenant_status_created ON orders (tenant_id, status, created_at DESC);

CREATE TABLE ledger_entries (
    id BIGSERIAL PRIMARY KEY,
    account_id BIGINT NOT NULL,
    amount_cents BIGINT NOT NULL,
    entry_type VARCHAR(16) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT NOW()
);

COMMENT ON TABLE ledger_entries IS 'Immutable double-entry financial ledger @sqloptz:append-only @sqloptz:global';

CREATE TABLE big_events (
    id BIGSERIAL PRIMARY KEY,
    category VARCHAR(64) NOT NULL,
    payload TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT NOW()
);

COMMENT ON TABLE big_events IS 'High-volume telemetry events @sqloptz:global';

-- Composite index (category, created_at) so querying only created_at triggers LINT_INDEX_LEFTMOST_PREFIX
CREATE INDEX idx_big_events_cat_created ON big_events (category, created_at DESC);

INSERT INTO plans (code, name, monthly_cents) VALUES
    ('FREE', 'Starter Free', 0),
    ('PRO', 'Business Pro', 4900),
    ('ENTERPRISE', 'Enterprise Dedicated', 29900);

INSERT INTO customers (tenant_id, full_name, email, phone, cccd, plan_code) VALUES
    (1, 'Nguyen Van An',   'an@acme.vn',    '84901234561', '079099000101', 'PRO'),
    (1, 'Tran Thi Binh',   'binh@acme.vn',  '84901234562', '079099000102', 'PRO'),
    (1, 'Le Minh Cuong',   'cuong@acme.vn', '84901234563', '079099000103', 'ENTERPRISE'),
    (1, 'Pham Gia Dung',   'dung@acme.vn',  '84901234564', '079099000104', 'FREE'),
    (1, 'Hoang Yen Em',    'em@acme.vn',    '84901234565', '079099000105', 'PRO'),
    (1, 'Vu Quoc Phong',   'phong@acme.vn', '84901234566', '079099000106', 'PRO'),
    (1, 'Dang Thu Ha',     'ha@acme.vn',    '84901234567', '079099000107', 'ENTERPRISE'),
    (1, 'Bui Anh Khoa',    'khoa@acme.vn',  '84901234568', '079099000108', 'FREE'),
    (1, 'Do Thanh Lan',    'lan@acme.vn',   '84901234569', '079099000109', 'PRO'),
    (1, 'Ngo Duc Minh',    'minh@acme.vn',  '84901234570', '079099000110', 'PRO'),
    (1, 'Ly Bao Nam',      'nam@acme.vn',   '84901234571', '079099000111', 'ENTERPRISE'),
    (1, 'Truong My Oanh',  'oanh@acme.vn',  '84901234572', '079099000112', 'PRO'),
    (2, 'External Tenant', 'ext@other.io',  '84909999999', '079099999999', 'ENTERPRISE');

INSERT INTO orders (tenant_id, customer_id, ref_customer_id, status, total_cents) VALUES
    (1, 1, 1, 'PAID', 250000),
    (1, 1, 1, 'SHIPPED', 125000),
    (1, 2, NULL, 'PAID', 90000),
    (1, 3, 3, 'PAID', 480000),
    (1, 4, NULL, 'PENDING', 65000),
    (1, 5, 5, 'PAID', 175000),
    (2, 13, 13, 'PAID', 990000);

INSERT INTO ledger_entries (account_id, amount_cents, entry_type) VALUES
    (1001, 500000, 'CREDIT'),
    (1001, -120000, 'DEBIT'),
    (1002, 850000, 'CREDIT');

INSERT INTO big_events (category, payload, created_at)
SELECT 'tx_' || (g % 10),
       'event_payload_' || g,
       NOW() - ((g % 365) || ' hours')::interval
FROM generate_series(1, 2500) g;

ANALYZE plans;
ANALYZE customers;
ANALYZE orders;
ANALYZE ledger_entries;
ANALYZE big_events;
