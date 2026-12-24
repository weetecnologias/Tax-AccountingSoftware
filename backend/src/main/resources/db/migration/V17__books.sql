-- Books: receipts settled against invoices, signed-off report versions, chart templates, bank statement layouts.

-- Which receipt or payment (a journal line on the receivable or payable ledger) settled which invoice.
CREATE TABLE settlement_allocations (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id  UUID NOT NULL REFERENCES organisations (id),
    client_id        UUID NOT NULL REFERENCES clients (id),
    party_id         UUID NOT NULL REFERENCES parties (id),
    line_id          UUID NOT NULL REFERENCES journal_entry_lines (id),
    invoice_id       UUID NOT NULL REFERENCES invoices (id),
    amount           NUMERIC(19,2) NOT NULL CHECK (amount > 0),
    created_by       UUID NOT NULL REFERENCES users (id),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ux_settlement UNIQUE (line_id, invoice_id)
);
SELECT app_isolate('settlement_allocations');
CREATE INDEX ix_settlement_party ON settlement_allocations (client_id, party_id);
CREATE INDEX ix_settlement_invoice ON settlement_allocations (invoice_id);

-- A report as it stood when it was prepared for review. The content never changes afterwards.
CREATE TABLE report_versions (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id  UUID NOT NULL REFERENCES organisations (id),
    client_id        UUID NOT NULL REFERENCES clients (id),
    report           VARCHAR(30) NOT NULL,
    params           VARCHAR(400) NOT NULL,
    period_label     VARCHAR(300) NOT NULL,
    version_no       INT NOT NULL,
    content          JSONB NOT NULL,
    content_hash     VARCHAR(64) NOT NULL,
    status           VARCHAR(10) NOT NULL DEFAULT 'PREPARED' CHECK (status IN ('PREPARED','REVIEWED','RETURNED')),
    prepared_by      UUID NOT NULL REFERENCES users (id),
    prepared_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    reviewed_by      UUID REFERENCES users (id),
    reviewed_at      TIMESTAMPTZ,
    review_comment   VARCHAR(1000),
    self_reviewed    BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT ux_report_version UNIQUE (client_id, report, params, version_no),
    CONSTRAINT ck_report_reviewed CHECK (status = 'PREPARED' OR (reviewed_by IS NOT NULL AND reviewed_at IS NOT NULL))
);
SELECT app_isolate('report_versions');
CREATE FUNCTION report_versions_guard() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' OR OLD.status <> 'PREPARED' OR NEW.content <> OLD.content OR NEW.content_hash <> OLD.content_hash
       OR NEW.params <> OLD.params OR NEW.version_no <> OLD.version_no OR NEW.prepared_by <> OLD.prepared_by THEN
        RAISE EXCEPTION 'Report versions are a record of what was reviewed and cannot be changed';
    END IF;
    RETURN NEW;
END $$ LANGUAGE plpgsql;
CREATE TRIGGER trg_report_versions_guard BEFORE UPDATE OR DELETE ON report_versions FOR EACH ROW EXECUTE FUNCTION report_versions_guard();

-- A firm's own charts of accounts. Every change is a new version; clients keep the one they were set up with.
CREATE TABLE chart_templates (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id  UUID NOT NULL REFERENCES organisations (id),
    code             VARCHAR(20) NOT NULL,
    version_no       INT NOT NULL,
    name             VARCHAR(120) NOT NULL,
    description      VARCHAR(500),
    entity_types     VARCHAR(500) NOT NULL DEFAULT '',
    accounts         JSONB NOT NULL,
    retired          BOOLEAN NOT NULL DEFAULT FALSE,
    created_by       UUID NOT NULL REFERENCES users (id),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ux_chart_template UNIQUE (organisation_id, code, version_no)
);
SELECT app_isolate('chart_templates');
CREATE TABLE client_charts (
    client_id        UUID PRIMARY KEY REFERENCES clients (id),
    organisation_id  UUID NOT NULL REFERENCES organisations (id),
    template_code    VARCHAR(20) NOT NULL,
    version_no       INT NOT NULL,
    applied_by       UUID REFERENCES users (id),
    applied_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
SELECT app_isolate('client_charts');
INSERT INTO client_charts (client_id, organisation_id, template_code, version_no)
SELECT DISTINCT a.client_id, a.organisation_id, 'IN-STANDARD', 1 FROM ledger_accounts a WHERE a.template_code LIKE 'IN-STANDARD:%';

-- How to read a bank's statement when the headings are not recognised.
CREATE TABLE bank_statement_layouts (
    ledger_account_id UUID PRIMARY KEY REFERENCES ledger_accounts (id),
    organisation_id   UUID NOT NULL REFERENCES organisations (id),
    client_id         UUID NOT NULL REFERENCES clients (id),
    layout            JSONB NOT NULL,
    updated_by        UUID NOT NULL REFERENCES users (id),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);
SELECT app_isolate('bank_statement_layouts');
-- A long statement waiting for its background import; the row goes when the import ends.
CREATE TABLE bank_statement_uploads (
    id                UUID PRIMARY KEY,
    organisation_id   UUID NOT NULL REFERENCES organisations (id),
    client_id         UUID NOT NULL REFERENCES clients (id),
    ledger_account_id UUID NOT NULL REFERENCES ledger_accounts (id),
    filename          VARCHAR(255) NOT NULL,
    data_encrypted    BYTEA NOT NULL,
    layout            JSONB,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);
SELECT app_isolate('bank_statement_uploads');
