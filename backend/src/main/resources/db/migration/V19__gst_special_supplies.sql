-- Exports, SEZ supplies and deemed exports; credit shared between taxable and exempt supplies (CGST Rules 42 and 43).

ALTER TABLE invoices
    ADD COLUMN gst_treatment      VARCHAR(20) NOT NULL DEFAULT 'REGULAR'
        CHECK (gst_treatment IN ('REGULAR','EXPORT_WITH_TAX','EXPORT_LUT','SEZ_WITH_TAX','SEZ_LUT','DEEMED_EXPORT')),
    ADD COLUMN shipping_bill_no   VARCHAR(15) CHECK (shipping_bill_no ~ '^[0-9]{3,15}$'),
    ADD COLUMN shipping_bill_date DATE,
    ADD COLUMN port_code          VARCHAR(6) CHECK (port_code ~ '^[A-Z0-9]{6}$'),
    ADD CONSTRAINT ck_shipping_bill CHECK ((shipping_bill_no IS NULL) = (shipping_bill_date IS NULL) AND (shipping_bill_no IS NULL) = (port_code IS NULL));

-- The shipping bill arrives after the invoice is posted, so it may still be added; the kind of supply may not change.
CREATE OR REPLACE FUNCTION invoices_guard() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' AND OLD.status = 'POSTED' THEN
        RAISE EXCEPTION 'Posted invoices cannot be deleted';
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.status = 'POSTED' AND (
           NEW.status <> 'POSTED' OR NEW.grand_total <> OLD.grand_total OR NEW.taxable_total <> OLD.taxable_total
        OR NEW.invoice_number IS DISTINCT FROM OLD.invoice_number OR NEW.invoice_date <> OLD.invoice_date
        OR NEW.party_id <> OLD.party_id OR NEW.journal_entry_id IS DISTINCT FROM OLD.journal_entry_id
        OR NEW.gst_treatment <> OLD.gst_treatment) THEN
        RAISE EXCEPTION 'Posted invoices are immutable';
    END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END;
$$ LANGUAGE plpgsql;

-- Letter of undertaking: supplies without payment of tax need one for the year.
CREATE TABLE gst_luts (
    gst_registration_id UUID        NOT NULL REFERENCES gst_registrations (id),
    organisation_id     UUID        NOT NULL DEFAULT app_org() REFERENCES organisations (id),
    financial_year      VARCHAR(7)  NOT NULL CHECK (financial_year ~ '^[0-9]{4}-[0-9]{2}$'),
    arn                 VARCHAR(20) NOT NULL,
    filed_on            DATE        NOT NULL,
    recorded_by         UUID        NOT NULL REFERENCES users (id),
    recorded_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (gst_registration_id, financial_year)
);
SELECT app_isolate('gst_luts');

ALTER TABLE itc_decisions
    ADD COLUMN common        BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN capital_goods BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN part_private  BOOLEAN NOT NULL DEFAULT false,
    ADD CONSTRAINT ck_itc_common CHECK (NOT common OR eligibility = 'ELIGIBLE'),
    ADD CONSTRAINT ck_itc_flags CHECK (common OR NOT (capital_goods OR part_private));

INSERT INTO tax_rules (code, name, category, kind) VALUES ('GST.COMMON_CREDIT', 'Credit shared with exempt supplies (Rules 42 and 43)', 'GST', 'VALUES');
INSERT INTO tax_rule_versions (rule_id, version_no, effective_from, applies_to, legal_reference, official_source, change_note, parameters, test_cases, status)
SELECT id, 1, '2020-04-01', 'Taxpayers with taxable and exempt supplies, except builders', 'CGST Rules 42 and 43; CGST Act s.17(2), 50(1)',
       'CBIC Tax Information Portal, CGST Rules, chapter V',
       'Rule 43 still refers to Tr, whose definition was omitted from 1 April 2020; the credit of all common capital goods within their life is used. Builders follow a carpet-area method that is not covered.',
       '{"privateUsePercent":"5","capitalGoodsMonths":"60","interest":"18","settleByMonth":"9"}',
       '[{"input":{"field":"privateUsePercent"},"expect":"5"},{"input":{"field":"capitalGoodsMonths"},"expect":"60"}]', 'IN_REVIEW'
FROM tax_rules WHERE code = 'GST.COMMON_CREDIT';
