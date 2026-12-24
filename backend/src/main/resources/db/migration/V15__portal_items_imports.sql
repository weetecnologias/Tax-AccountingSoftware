-- Client portal: what the firm asks for and what it shares.
CREATE TABLE document_requests (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id  UUID NOT NULL REFERENCES organisations (id),
    client_id        UUID NOT NULL REFERENCES clients (id),
    title            VARCHAR(200) NOT NULL,
    details          VARCHAR(1000),
    document_type    VARCHAR(40) NOT NULL,
    due_on           DATE,
    status           VARCHAR(10) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','SUBMITTED','CLOSED')),
    client_note      VARCHAR(1000),
    review_note      VARCHAR(1000),
    created_by       UUID NOT NULL REFERENCES users (id),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    submitted_at     TIMESTAMPTZ,
    closed_at        TIMESTAMPTZ
);
SELECT app_isolate('document_requests');
CREATE INDEX ix_document_requests ON document_requests (client_id, status);
ALTER TABLE documents ADD COLUMN request_id UUID REFERENCES document_requests (id);

CREATE TABLE filing_shares (
    filing_id        UUID PRIMARY KEY REFERENCES tax_filings (id) ON DELETE CASCADE,
    organisation_id  UUID NOT NULL REFERENCES organisations (id),
    client_id        UUID NOT NULL REFERENCES clients (id),
    shared_by        UUID NOT NULL REFERENCES users (id),
    shared_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    decision         VARCHAR(10) CHECK (decision IN ('CONFIRMED','QUERY')),
    comment          VARCHAR(1000),
    decided_by       UUID REFERENCES users (id),
    decided_at       TIMESTAMPTZ
);
SELECT app_isolate('filing_shares');

-- A portal login may never hold a staff role, whatever the application does.
CREATE FUNCTION portal_role_guard() RETURNS trigger AS $$
DECLARE portal BOOLEAN; role_code TEXT;
BEGIN
    SELECT client_id IS NOT NULL INTO portal FROM users WHERE id = NEW.user_id;
    SELECT code INTO role_code FROM roles WHERE id = NEW.role_id;
    IF portal IS DISTINCT FROM (role_code = 'CLIENT_PORTAL') THEN
        RAISE EXCEPTION 'Client logins and staff roles cannot be mixed';
    END IF;
    RETURN NEW;
END $$ LANGUAGE plpgsql;
CREATE TRIGGER trg_portal_role BEFORE INSERT OR UPDATE ON user_roles FOR EACH ROW EXECUTE FUNCTION portal_role_guard();

-- Items and stock
CREATE TABLE items (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id  UUID NOT NULL REFERENCES organisations (id),
    client_id        UUID NOT NULL REFERENCES clients (id),
    code             VARCHAR(40) NOT NULL,
    name             VARCHAR(200) NOT NULL,
    kind             VARCHAR(10) NOT NULL CHECK (kind IN ('GOODS','SERVICE')),
    unit             VARCHAR(10) NOT NULL,
    hsn_sac          VARCHAR(8) NOT NULL,
    gst_rate         NUMERIC(6,3) NOT NULL CHECK (gst_rate >= 0),
    sale_price       NUMERIC(19,2),
    purchase_price   NUMERIC(19,2),
    opening_qty      NUMERIC(19,3) NOT NULL DEFAULT 0 CHECK (opening_qty >= 0),
    opening_value    NUMERIC(19,2) NOT NULL DEFAULT 0 CHECK (opening_value >= 0),
    reorder_level    NUMERIC(19,3),
    active           BOOLEAN NOT NULL DEFAULT TRUE,
    version          BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT ux_item_code UNIQUE (client_id, code)
);
SELECT app_isolate('items');
CREATE TABLE stock_adjustments (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id  UUID NOT NULL REFERENCES organisations (id),
    client_id        UUID NOT NULL REFERENCES clients (id),
    item_id          UUID NOT NULL REFERENCES items (id),
    adjusted_on      DATE NOT NULL,
    quantity         NUMERIC(19,3) NOT NULL CHECK (quantity <> 0),
    reason           VARCHAR(300) NOT NULL,
    created_by       UUID NOT NULL REFERENCES users (id),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
SELECT app_isolate('stock_adjustments');
ALTER TABLE invoice_lines ADD COLUMN item_id UUID REFERENCES items (id);
CREATE INDEX ix_invoice_lines_item ON invoice_lines (item_id) WHERE item_id IS NOT NULL;

-- Budgets per account and year
CREATE TABLE budgets (
    client_id        UUID NOT NULL REFERENCES clients (id),
    organisation_id  UUID NOT NULL REFERENCES organisations (id),
    start_year       INT  NOT NULL,
    account_id       UUID NOT NULL REFERENCES ledger_accounts (id),
    amount           NUMERIC(19,2) NOT NULL,
    PRIMARY KEY (client_id, start_year, account_id)
);
SELECT app_isolate('budgets');

-- Assistant: off for every firm until its administrator turns it on. Every exchange is kept.
CREATE TABLE assistant_settings (
    organisation_id  UUID PRIMARY KEY REFERENCES organisations (id),
    enabled          BOOLEAN NOT NULL DEFAULT FALSE,
    changed_by       UUID REFERENCES users (id),
    changed_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
SELECT app_isolate('assistant_settings');
CREATE TABLE assistant_exchanges (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id  UUID NOT NULL REFERENCES organisations (id),
    client_id        UUID REFERENCES clients (id),
    user_id          UUID NOT NULL REFERENCES users (id),
    purpose          VARCHAR(20) NOT NULL,
    question         TEXT NOT NULL,
    context_sent     TEXT NOT NULL,
    answer           TEXT NOT NULL,
    model            VARCHAR(80) NOT NULL,
    input_tokens     BIGINT NOT NULL,
    output_tokens    BIGINT NOT NULL,
    asked_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);
SELECT app_isolate('assistant_exchanges');
CREATE INDEX ix_assistant_exchanges ON assistant_exchanges (user_id, asked_at DESC);
