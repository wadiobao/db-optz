CREATE TABLE customers (
    id BIGSERIAL PRIMARY KEY,
    full_name TEXT NOT NULL,
    email TEXT NOT NULL,
    cccd TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_customers_email ON customers (email);

CREATE TABLE ledger_entries (
    id BIGSERIAL PRIMARY KEY,
    account_id BIGINT NOT NULL,
    amount_cents BIGINT NOT NULL,
    entry_type TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT NOW()
);

CREATE TABLE orders (
    order_id BIGSERIAL PRIMARY KEY,
    customer_id BIGINT NOT NULL,
    ref_customer_id BIGINT,
    total_cents BIGINT NOT NULL
);

CREATE TABLE big_events (
    id BIGSERIAL PRIMARY KEY,
    category TEXT NOT NULL,
    payload TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT NOW()
);

INSERT INTO customers (full_name, email, cccd) VALUES
    ('Nguyen Van A', 'a@example.com', '079099000111'),
    ('Tran Thi B', 'b@example.com', '079099000222'),
    ('Le Minh C', 'c@example.com', '079099000333');

INSERT INTO ledger_entries (account_id, amount_cents, entry_type) VALUES
    (1001, 500000, 'CREDIT'),
    (1001, -120000, 'DEBIT');

INSERT INTO orders (customer_id, ref_customer_id, total_cents) VALUES
    (1, 1, 250000),
    (2, NULL, 90000);

INSERT INTO big_events (category, payload)
SELECT 'tx_' || (g % 10), 'event_payload_' || g
FROM generate_series(1, 2500) g;

ANALYZE customers;
ANALYZE ledger_entries;
ANALYZE orders;
ANALYZE big_events;
