-- TDS on salaries (s.392) and on payments to non-residents (s.393(2)), and the details the quarterly files need.
CREATE TABLE employees (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    client_id       UUID NOT NULL REFERENCES clients (id),
    name            VARCHAR(75) NOT NULL,
    pan_encrypted   BYTEA,
    pan_last4       VARCHAR(4),
    joined_on       DATE,
    left_on         DATE,
    monthly_salary  NUMERIC(19,2) NOT NULL CHECK (monthly_salary >= 0),
    declared        JSONB NOT NULL DEFAULT '{}',
    active          BOOLEAN NOT NULL DEFAULT TRUE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (left_on IS NULL OR joined_on IS NULL OR left_on >= joined_on)
);
SELECT app_isolate('employees');
CREATE INDEX ix_employees ON employees (client_id, lower(name));

CREATE TABLE non_resident_payees (
    party_id         UUID PRIMARY KEY REFERENCES parties (id) ON DELETE CASCADE,
    organisation_id  UUID NOT NULL REFERENCES organisations (id),
    client_id        UUID NOT NULL REFERENCES clients (id),
    status_code      SMALLINT NOT NULL CHECK (status_code BETWEEN 1 AND 10),
    country_code     SMALLINT NOT NULL,
    old_regime       BOOLEAN NOT NULL DEFAULT FALSE,
    residency_valid_to DATE,
    form41_reference VARCHAR(40),
    foreign_tax_id   VARCHAR(25),
    address          VARCHAR(150),
    email            VARCHAR(75),
    phone            VARCHAR(15),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
SELECT app_isolate('non_resident_payees');

-- The person responsible for deducting tax, named in every quarterly statement
CREATE TABLE tds_deductors (
    client_id       UUID PRIMARY KEY REFERENCES clients (id),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    category        VARCHAR(1) NOT NULL,
    person_name     VARCHAR(75) NOT NULL,
    designation     VARCHAR(20) NOT NULL,
    pan_encrypted   BYTEA NOT NULL,
    pan_last4       VARCHAR(4) NOT NULL,
    phone           VARCHAR(10) NOT NULL,
    email           VARCHAR(75) NOT NULL,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
SELECT app_isolate('tds_deductors');

ALTER TABLE withholding_entries ALTER COLUMN party_id DROP NOT NULL;
ALTER TABLE withholding_entries
    ADD COLUMN kind VARCHAR(12) NOT NULL DEFAULT 'RESIDENT' CHECK (kind IN ('RESIDENT','SALARY','NON_RESIDENT')),
    ADD COLUMN employee_id UUID REFERENCES employees (id),
    ADD COLUMN details JSONB NOT NULL DEFAULT '{}',
    ADD CONSTRAINT ck_withholding_payee CHECK ((kind = 'SALARY') = (employee_id IS NOT NULL) AND (kind = 'SALARY') = (party_id IS NULL));

CREATE FUNCTION seed_rule21(p_code text, p_name text, p_kind text, p_from date, p_to date, p_ref text, p_src text, p_note text, p_params jsonb, p_tests jsonb) RETURNS void AS $$
DECLARE rid uuid;
BEGIN
    INSERT INTO tax_rules (code, name, category, kind) VALUES (p_code, p_name, 'TDS', p_kind) ON CONFLICT (code) DO NOTHING;
    SELECT id INTO rid FROM tax_rules WHERE code = p_code;
    INSERT INTO tax_rule_versions (rule_id, version_no, effective_from, effective_to, legal_reference, official_source, change_note, parameters, test_cases, status)
    VALUES (rid, (SELECT count(*) + 1 FROM tax_rule_versions WHERE rule_id = rid), p_from, p_to, p_ref, p_src, p_note, p_params, p_tests, 'IN_REVIEW');
END $$ LANGUAGE plpgsql;

SELECT seed_rule21('TDS.SALARY', 'Salaries', 'VALUES', '2025-04-01', '2026-03-31', 's.192, 206AA (1961)', 'Income-tax Act 1961', 'Tax is the average rate on the estimated income of the year.',
 '{"section":"192","form":"24Q","paymentCode":"92B","noPanRate":"20"}', '[{"input":{"field":"noPanRate"},"expect":"20"}]');
SELECT seed_rule21('TDS.SALARY', 'Salaries', 'VALUES', '2026-04-01', NULL, 's.392, 397(2) (2025)', 'Income-tax Act 2025; Form 138 file format', 'Payment code 1002 is for employers other than government.',
 '{"section":"392","form":"138","paymentCode":"1002","noPanRate":"20"}', '[{"input":{"field":"noPanRate"},"expect":"20"}]');
SELECT seed_rule21('TDS.NR.SETTINGS', 'Non-residents: common settings', 'VALUES', '2026-04-01', NULL, 's.397(2), 159(8) (2025); rules 217, 220 (2026)', 'Income-tax Act 2025',
 'Not settled: whether surcharge and cess are added to a treaty rate (several tribunal orders say no) and to the 20% rate without PAN. Both are set to no here.',
 '{"noPanRate":"20","surchargeOnTreaty":"no","surchargeOnNoPan":"no","remittanceLimit":"500000"}', '[{"input":{"field":"noPanRate"},"expect":"20"}]');
SELECT seed_rule21('TDS.NR.SURCHARGE', 'Non-residents: surcharge', 'LIST', '2026-04-01', NULL, 'Finance Act 2026 s.3(7)', 'Commentary on the Finance Act 2026; official text not opened',
 'The 15% cap on dividends of foreign investors under Sl. 15 and 16 is not applied.',
 '{"items":[{"payee":"INDIVIDUAL","above":"5000000","rate":"10","newRegimeRate":"10"},{"payee":"INDIVIDUAL","above":"10000000","rate":"15","newRegimeRate":"15"},{"payee":"INDIVIDUAL","above":"20000000","rate":"25","newRegimeRate":"25"},{"payee":"INDIVIDUAL","above":"50000000","rate":"37","newRegimeRate":"25"},{"payee":"AOP_COMPANIES","above":"5000000","rate":"10","newRegimeRate":"10"},{"payee":"AOP_COMPANIES","above":"10000000","rate":"15","newRegimeRate":"15"},{"payee":"COOPERATIVE","above":"10000000","rate":"7","newRegimeRate":"7"},{"payee":"COOPERATIVE","above":"100000000","rate":"12","newRegimeRate":"12"},{"payee":"FIRM","above":"10000000","rate":"12","newRegimeRate":"12"},{"payee":"COMPANY","above":"10000000","rate":"2","newRegimeRate":"2"},{"payee":"COMPANY","above":"100000000","rate":"5","newRegimeRate":"5"}]}',
 '[{"input":{"key":"above","value":"50000000"},"expect":"25","field":"newRegimeRate"}]');
SELECT seed_rule21(c, n, 'VALUES', '2026-04-01', NULL, 's.393(2) Sl.17 (2025); Finance Act 2026, First Schedule, Part II', 'Commentary on the Finance Act 2026; payment code and nature from the Form 144 file format', note,
 jsonb_build_object('section', '393(2) Sl.17', 'form', '144', 'paymentCode', '1057', 'nature', nature, 'rateOther', o, 'rateCompany', co, 'noPanRelief', relief), jsonb_build_array(jsonb_build_object('input', jsonb_build_object('field', 'rateCompany'), 'expect', co)))
FROM (VALUES
 ('TDS.NR.ROYALTY', 'Royalty', '49', '20', '20', 'yes', 'Agreements made before April 1976 have other rates.'),
 ('TDS.NR.TECHNICAL', 'Fees for technical services', '21', '20', '20', 'yes', NULL),
 ('TDS.NR.INTEREST', 'Interest on foreign currency debt', '27', '20', '20', 'yes', 'Concessional 5% borrowings (Sl. 2 to 5) are not covered.'),
 ('TDS.NR.DIVIDEND', 'Dividend', '73', '20', '20', 'yes', 'Dividends of IFSC units have a 10% rate and another nature code.'),
 ('TDS.NR.CAPITAL_GAIN', 'Long-term capital gains', '68', '12.5', '12.5', 'yes', 'Enter the gain, not the sale price.'),
 ('TDS.NR.OTHER', 'Other income of a non-resident', '99', '30', '35', 'no', NULL)) t(c, n, nature, o, co, relief, note);
DROP FUNCTION seed_rule21;
