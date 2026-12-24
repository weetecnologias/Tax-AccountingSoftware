-- One workflow for every return and computation: prepare → review → approve → file on the official portal → record the acknowledgement.
CREATE TABLE tax_filings (
    id                   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id      UUID NOT NULL REFERENCES organisations (id),
    client_id            UUID NOT NULL REFERENCES clients (id),
    filing_type          VARCHAR(30) NOT NULL,
    gst_registration_id  UUID REFERENCES gst_registrations (id),
    period_start         DATE NOT NULL,
    period_end           DATE NOT NULL,
    revision_no          INT  NOT NULL DEFAULT 0,
    status               VARCHAR(12) NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT','IN_REVIEW','APPROVED','FILED')),
    inputs               JSONB NOT NULL DEFAULT '{}',
    data                 JSONB NOT NULL,
    provisional          BOOLEAN NOT NULL,
    prepared_by          UUID NOT NULL REFERENCES users (id),
    prepared_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    submitted_by         UUID REFERENCES users (id),
    approved_by          UUID REFERENCES users (id),
    approved_at          TIMESTAMPTZ,
    self_approved        BOOLEAN NOT NULL DEFAULT FALSE,
    review_comment       VARCHAR(1000),
    filed_on             DATE,
    filed_by             UUID REFERENCES users (id),
    reference_no         VARCHAR(100),
    version              BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT ck_filed CHECK (status <> 'FILED' OR (filed_on IS NOT NULL AND reference_no IS NOT NULL AND approved_by IS NOT NULL)),
    CONSTRAINT ck_filing_period CHECK (period_end >= period_start)
);
SELECT app_isolate('tax_filings');
CREATE UNIQUE INDEX ux_tax_filing ON tax_filings (client_id, filing_type, period_end, revision_no,
    COALESCE(gst_registration_id, '00000000-0000-0000-0000-000000000000'));

-- Figures of an approved return cannot be edited; a filed return is final (a correction is a new revision).
CREATE FUNCTION tax_filings_guard() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF OLD.status <> 'DRAFT' THEN RAISE EXCEPTION 'Only draft returns can be deleted'; END IF;
        RETURN OLD;
    END IF;
    IF OLD.status = 'FILED' THEN RAISE EXCEPTION 'A filed return cannot be changed'; END IF;
    IF OLD.status = 'APPROVED' AND NEW.status IN ('APPROVED','FILED') AND (NEW.data <> OLD.data OR NEW.inputs <> OLD.inputs) THEN
        RAISE EXCEPTION 'An approved return cannot be changed; reopen it first';
    END IF;
    RETURN NEW;
END $$ LANGUAGE plpgsql;
CREATE TRIGGER trg_tax_filings_guard BEFORE UPDATE OR DELETE ON tax_filings FOR EACH ROW EXECUTE FUNCTION tax_filings_guard();

-- GSTR-2B documents and their match with the purchase register
CREATE TABLE gst_inward_docs (
    id                   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id      UUID NOT NULL REFERENCES organisations (id),
    client_id            UUID NOT NULL REFERENCES clients (id),
    gst_registration_id  UUID NOT NULL REFERENCES gst_registrations (id),
    period_end           DATE NOT NULL,
    supplier_gstin       VARCHAR(15) NOT NULL,
    supplier_name        VARCHAR(200),
    doc_type             VARCHAR(12) NOT NULL CHECK (doc_type IN ('INVOICE','CREDIT_NOTE','DEBIT_NOTE')),
    doc_number           VARCHAR(30) NOT NULL,
    doc_date             DATE NOT NULL,
    reverse_charge       BOOLEAN NOT NULL DEFAULT FALSE,
    itc_available        BOOLEAN NOT NULL DEFAULT TRUE,
    itc_reason           VARCHAR(200),
    taxable              NUMERIC(19,2) NOT NULL,
    igst                 NUMERIC(19,2) NOT NULL,
    cgst                 NUMERIC(19,2) NOT NULL,
    sgst                 NUMERIC(19,2) NOT NULL,
    cess                 NUMERIC(19,2) NOT NULL DEFAULT 0,
    match_status         VARCHAR(20) NOT NULL DEFAULT 'MISSING_IN_BOOKS'
                         CHECK (match_status IN ('MATCHED','MISMATCH','PROBABLE','MISSING_IN_BOOKS')),
    match_note           VARCHAR(300),
    invoice_id           UUID REFERENCES invoices (id),
    manual_match         BOOLEAN NOT NULL DEFAULT FALSE,
    ims_action           VARCHAR(10) NOT NULL DEFAULT 'NONE' CHECK (ims_action IN ('NONE','ACCEPT','REJECT','PENDING')),
    ims_remark           VARCHAR(300),
    CONSTRAINT ux_inward_doc UNIQUE (gst_registration_id, period_end, supplier_gstin, doc_type, doc_number)
);
SELECT app_isolate('gst_inward_docs');
CREATE INDEX ix_inward_invoice ON gst_inward_docs (invoice_id);

CREATE TABLE itc_decisions (
    invoice_id        UUID PRIMARY KEY REFERENCES invoices (id),
    organisation_id   UUID NOT NULL REFERENCES organisations (id),
    client_id         UUID NOT NULL REFERENCES clients (id),
    eligibility       VARCHAR(12) NOT NULL DEFAULT 'ELIGIBLE' CHECK (eligibility IN ('ELIGIBLE','BLOCKED','INELIGIBLE')),
    reason            VARCHAR(300),
    decided_by        UUID REFERENCES users (id),
    claimed_filing_id UUID REFERENCES tax_filings (id),
    CONSTRAINT ck_itc_reason CHECK (eligibility = 'ELIGIBLE' OR reason IS NOT NULL)
);
SELECT app_isolate('itc_decisions');

CREATE TABLE tax_challans (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    client_id       UUID NOT NULL REFERENCES clients (id),
    tax             VARCHAR(12) NOT NULL CHECK (tax IN ('GST','TDS','TCS','INCOME_TAX')),
    gst_registration_id UUID REFERENCES gst_registrations (id),
    period_end      DATE NOT NULL,
    heads           JSONB NOT NULL,
    total           NUMERIC(19,2) NOT NULL CHECK (total > 0),
    paid_on         DATE NOT NULL,
    reference_no    VARCHAR(100) NOT NULL,
    bsr_code        VARCHAR(10),
    bank_account_id UUID NOT NULL REFERENCES ledger_accounts (id),
    journal_id      UUID REFERENCES journal_entries (id),
    created_by      UUID NOT NULL REFERENCES users (id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ux_challan UNIQUE (client_id, tax, reference_no)
);
SELECT app_isolate('tax_challans');

-- Files for the e-invoice and e-way bill portals, and the numbers those portals return
CREATE TABLE invoice_portal_refs (
    invoice_id      UUID PRIMARY KEY REFERENCES invoices (id),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    irn             VARCHAR(64) CHECK (irn ~ '^[0-9a-f]{64}$'),
    ack_no          VARCHAR(30),
    ack_date        DATE,
    eway_bill_no    VARCHAR(12) CHECK (eway_bill_no ~ '^[0-9]{12}$'),
    eway_valid_until DATE,
    updated_by      UUID REFERENCES users (id),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
SELECT app_isolate('invoice_portal_refs');

CREATE TABLE tax_notices (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    client_id       UUID NOT NULL REFERENCES clients (id),
    tax             VARCHAR(12) NOT NULL CHECK (tax IN ('GST','INCOME_TAX','TDS')),
    notice_type     VARCHAR(60) NOT NULL,
    reference_no    VARCHAR(100) NOT NULL,
    period_label    VARCHAR(40),
    issued_on       DATE NOT NULL,
    reply_due       DATE NOT NULL,
    demand          NUMERIC(19,2),
    subject         VARCHAR(500) NOT NULL,
    status          VARCHAR(16) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','REPLY_DRAFTED','REPLY_APPROVED','REPLIED','CLOSED')),
    reply           TEXT,
    reply_by        UUID REFERENCES users (id),
    approved_by     UUID REFERENCES users (id),
    replied_on      DATE,
    reply_reference VARCHAR(100),
    document_id     UUID REFERENCES documents (id),
    work_item_id    UUID REFERENCES work_items (id),
    created_by      UUID NOT NULL REFERENCES users (id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    version         BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT ux_notice UNIQUE (client_id, reference_no)
);
SELECT app_isolate('tax_notices');

-- TDS deducted by the client and TCS collected
CREATE TABLE withholding_entries (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    client_id       UUID NOT NULL REFERENCES clients (id),
    tax             VARCHAR(3) NOT NULL CHECK (tax IN ('TDS','TCS')),
    party_id        UUID NOT NULL REFERENCES parties (id),
    rule_code       VARCHAR(60) NOT NULL,
    rule_version_id UUID NOT NULL REFERENCES tax_rule_versions (id),
    section         VARCHAR(40) NOT NULL,
    individual      BOOLEAN NOT NULL,
    pan_available   BOOLEAN NOT NULL,
    event_date      DATE NOT NULL,
    amount          NUMERIC(19,2) NOT NULL CHECK (amount > 0),
    taxed_amount    NUMERIC(19,2) NOT NULL,
    rate            NUMERIC(7,3) NOT NULL,
    tax_amount      NUMERIC(19,2) NOT NULL,
    note            VARCHAR(300),
    challan_id      UUID REFERENCES tax_challans (id),
    journal_id      UUID REFERENCES journal_entries (id),
    created_by      UUID NOT NULL REFERENCES users (id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
SELECT app_isolate('withholding_entries');
CREATE INDEX ix_withholding ON withholding_entries (client_id, tax, event_date);

CREATE TABLE fixed_assets (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    client_id       UUID NOT NULL REFERENCES clients (id),
    name            VARCHAR(200) NOT NULL,
    block           VARCHAR(40) NOT NULL,
    cost            NUMERIC(19,2) NOT NULL CHECK (cost > 0),
    acquired_on     DATE NOT NULL,
    put_to_use_on   DATE NOT NULL,
    useful_life_years NUMERIC(5,2),
    disposed_on     DATE,
    disposal_value  NUMERIC(19,2),
    created_by      UUID NOT NULL REFERENCES users (id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_asset_dates CHECK (put_to_use_on >= acquired_on AND (disposed_on IS NULL OR disposed_on >= acquired_on)),
    CONSTRAINT ck_disposal CHECK ((disposed_on IS NULL) = (disposal_value IS NULL))
);
SELECT app_isolate('fixed_assets');
CREATE TABLE asset_block_openings (
    client_id       UUID NOT NULL REFERENCES clients (id),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    start_year      INT NOT NULL,
    block           VARCHAR(40) NOT NULL,
    opening_wdv     NUMERIC(19,2) NOT NULL CHECK (opening_wdv >= 0),
    PRIMARY KEY (client_id, start_year, block)
);
SELECT app_isolate('asset_block_openings');

-- Income reported by the department (AIS, 26AS) or by payers (Form 16/16A), compared with the books
CREATE TABLE tax_statement_lines (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    client_id       UUID NOT NULL REFERENCES clients (id),
    start_year      INT NOT NULL,
    source          VARCHAR(10) NOT NULL CHECK (source IN ('AIS','26AS','FORM16','FORM16A')),
    category        VARCHAR(30) NOT NULL,
    payer           VARCHAR(200) NOT NULL,
    payer_tan       VARCHAR(10),
    amount          NUMERIC(19,2) NOT NULL,
    tax_deducted    NUMERIC(19,2) NOT NULL DEFAULT 0,
    remark          VARCHAR(300),
    accepted        BOOLEAN NOT NULL DEFAULT TRUE
);
SELECT app_isolate('tax_statement_lines');
CREATE INDEX ix_statement_lines ON tax_statement_lines (client_id, start_year);

INSERT INTO permissions (id, code, module, description) VALUES
    (gen_random_uuid(), 'TAX_READ',    'tax', 'View returns, challans, TDS, assets and notices'),
    (gen_random_uuid(), 'TAX_WRITE',   'tax', 'Prepare returns, import statements, record challans and filings'),
    (gen_random_uuid(), 'TAX_APPROVE', 'tax', 'Approve or reopen returns and notice replies');
INSERT INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id FROM roles r JOIN permissions p ON (p.code = 'TAX_READ' AND r.code IN ('ADMIN','PARTNER','ACCOUNTANT','VIEWER'))
    OR (p.code = 'TAX_WRITE' AND r.code IN ('ADMIN','PARTNER','ACCOUNTANT')) OR (p.code = 'TAX_APPROVE' AND r.code IN ('ADMIN','PARTNER'))
WHERE r.system_role;
