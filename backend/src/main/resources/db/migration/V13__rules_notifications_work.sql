-- Rules engine (spec part 23), notifications, compliance calendar and tasks.
CREATE EXTENSION IF NOT EXISTS btree_gist;

CREATE TABLE tax_rules (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    code        VARCHAR(60)  NOT NULL UNIQUE,
    name        VARCHAR(200) NOT NULL,
    category    VARCHAR(20)  NOT NULL CHECK (category IN ('GST','INCOME_TAX','TDS','TCS','DUE_DATE','DEPRECIATION')),
    kind        VARCHAR(20)  NOT NULL CHECK (kind IN ('SLAB_TAX','RATE_THRESHOLD','VALUES','LIST','DUE_DATE')),
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE TABLE tax_rule_versions (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    rule_id          UUID          NOT NULL REFERENCES tax_rules (id),
    version_no       INT           NOT NULL,
    effective_from   DATE          NOT NULL,
    effective_to     DATE,
    applies_to       VARCHAR(200)  NOT NULL DEFAULT 'All taxpayers',
    legal_reference  VARCHAR(300)  NOT NULL,
    official_source  VARCHAR(500)  NOT NULL,
    change_note      VARCHAR(1000),
    parameters       JSONB         NOT NULL,
    test_cases       JSONB         NOT NULL DEFAULT '[]',
    status           VARCHAR(20)   NOT NULL DEFAULT 'DRAFT'
                     CHECK (status IN ('DRAFT','IN_REVIEW','APPROVED','REJECTED','SUPERSEDED')),
    drafted_by       UUID REFERENCES users (id),
    drafted_at       TIMESTAMPTZ   NOT NULL DEFAULT now(),
    submitted_by     UUID REFERENCES users (id),
    reviewed_by      UUID REFERENCES users (id),
    reviewed_at      TIMESTAMPTZ,
    review_comment   VARCHAR(1000),
    CONSTRAINT ux_rule_version UNIQUE (rule_id, version_no),
    CONSTRAINT ck_rule_dates CHECK (effective_to IS NULL OR effective_to >= effective_from),
    CONSTRAINT ex_rule_overlap EXCLUDE USING gist (rule_id WITH =, daterange(effective_from, effective_to, '[]') WITH &&)
        WHERE (status = 'APPROVED')
);
CREATE INDEX ix_rule_versions ON tax_rule_versions (rule_id, effective_from DESC);

-- An approved version is a legal record: only its end date and superseded status may change.
CREATE FUNCTION tax_rule_versions_guard() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF OLD.status IN ('APPROVED','SUPERSEDED') THEN RAISE EXCEPTION 'Approved rule versions cannot be deleted'; END IF;
        RETURN OLD;
    END IF;
    IF OLD.status IN ('APPROVED','SUPERSEDED') AND (NEW.parameters <> OLD.parameters OR NEW.effective_from <> OLD.effective_from
        OR NEW.rule_id <> OLD.rule_id OR NEW.official_source <> OLD.official_source OR NEW.legal_reference <> OLD.legal_reference
        OR NEW.reviewed_by IS DISTINCT FROM OLD.reviewed_by OR NEW.status NOT IN ('APPROVED','SUPERSEDED')) THEN
        RAISE EXCEPTION 'Approved rule versions are immutable; create a new version';
    END IF;
    RETURN NEW;
END $$ LANGUAGE plpgsql;
CREATE TRIGGER trg_rule_versions_guard BEFORE UPDATE OR DELETE ON tax_rule_versions
    FOR EACH ROW EXECUTE FUNCTION tax_rule_versions_guard();
-- Firms read rules; only the platform (system transactions) writes them.
REVOKE INSERT, UPDATE, DELETE ON tax_rules, tax_rule_versions FROM taxpilot_app;

-- Which rule version each calculation used. Drives the impact list of an amendment.
CREATE TABLE rule_usages (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    client_id    UUID REFERENCES clients (id),
    rule_id      UUID        NOT NULL REFERENCES tax_rules (id),
    version_id   UUID        NOT NULL REFERENCES tax_rule_versions (id),
    entity_type  VARCHAR(40) NOT NULL,
    entity_id    UUID        NOT NULL,
    entity_label VARCHAR(200) NOT NULL,
    applies_on   DATE        NOT NULL,
    final        BOOLEAN     NOT NULL DEFAULT FALSE,
    used_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ux_rule_usage UNIQUE (entity_type, entity_id, rule_id)
);
SELECT app_isolate('rule_usages');
CREATE INDEX ix_rule_usage ON rule_usages (rule_id, applies_on);

-- ------------------------------------------------------------------ notifications
CREATE TABLE notifications (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    user_id      UUID          NOT NULL REFERENCES users (id),
    kind         VARCHAR(30)   NOT NULL,
    severity     VARCHAR(10)   NOT NULL DEFAULT 'INFO' CHECK (severity IN ('INFO','WARNING','URGENT')),
    title        VARCHAR(200)  NOT NULL,
    body         VARCHAR(1000),
    link         VARCHAR(300),
    dedupe_key   VARCHAR(200),
    created_at   TIMESTAMPTZ   NOT NULL DEFAULT now(),
    read_at      TIMESTAMPTZ,
    CONSTRAINT ux_notification_dedupe UNIQUE (user_id, dedupe_key)
);
SELECT app_isolate('notifications');
CREATE INDEX ix_notifications_user ON notifications (user_id, created_at DESC);

CREATE TABLE push_subscriptions (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    user_id      UUID          NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    endpoint     VARCHAR(1000) NOT NULL UNIQUE,
    created_at   TIMESTAMPTZ   NOT NULL DEFAULT now()
);
SELECT app_isolate('push_subscriptions');
-- Keys generated by the platform itself (encrypted with the application key).
CREATE TABLE platform_secrets (name VARCHAR(60) PRIMARY KEY, value_encrypted BYTEA NOT NULL, created_at TIMESTAMPTZ NOT NULL DEFAULT now());
REVOKE ALL ON platform_secrets FROM taxpilot_app;

-- ------------------------------------------------------------------ compliance calendar and tasks
CREATE TABLE work_items (
    id                   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organisation_id UUID NOT NULL REFERENCES organisations (id),
    client_id            UUID REFERENCES clients (id),
    kind                 VARCHAR(12)  NOT NULL CHECK (kind IN ('COMPLIANCE','TASK')),
    type_code            VARCHAR(40)  NOT NULL,
    title                VARCHAR(200) NOT NULL,
    description          VARCHAR(2000),
    gst_registration_id  UUID REFERENCES gst_registrations (id),
    period_start         DATE,
    period_end           DATE,
    due_date             DATE         NOT NULL,
    due_rule_version_id  UUID REFERENCES tax_rule_versions (id),
    status               VARCHAR(20)  NOT NULL DEFAULT 'PENDING'
                         CHECK (status IN ('PENDING','IN_PROGRESS','REVIEW','DONE','NOT_APPLICABLE')),
    priority             VARCHAR(10)  NOT NULL DEFAULT 'NORMAL' CHECK (priority IN ('LOW','NORMAL','HIGH')),
    assignee_id          UUID REFERENCES users (id),
    completed_on         DATE,
    completed_by         UUID REFERENCES users (id),
    reference_no         VARCHAR(100),
    created_by           UUID REFERENCES users (id),
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    version              BIGINT       NOT NULL DEFAULT 0,
    CONSTRAINT ck_done CHECK (status <> 'DONE' OR completed_on IS NOT NULL),
    CONSTRAINT ck_compliance CHECK (kind <> 'COMPLIANCE' OR (client_id IS NOT NULL AND period_end IS NOT NULL))
);
SELECT app_isolate('work_items');
CREATE UNIQUE INDEX ux_compliance_item ON work_items (client_id, type_code, period_end,
    COALESCE(gst_registration_id, '00000000-0000-0000-0000-000000000000')) WHERE kind = 'COMPLIANCE';
CREATE INDEX ix_work_due ON work_items (organisation_id, status, due_date);

INSERT INTO permissions (id, code, module, description) VALUES
    (gen_random_uuid(), 'WORK_READ',  'work', 'View tasks and the compliance calendar'),
    (gen_random_uuid(), 'WORK_WRITE', 'work', 'Create, assign and complete tasks and filings');
INSERT INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id FROM roles r JOIN permissions p ON p.code = 'WORK_READ' WHERE r.system_role AND r.code IN ('ADMIN','PARTNER','ACCOUNTANT','VIEWER');
INSERT INTO role_permissions (role_id, permission_id)
SELECT r.id, p.id FROM roles r JOIN permissions p ON p.code = 'WORK_WRITE' WHERE r.system_role AND r.code IN ('ADMIN','PARTNER','ACCOUNTANT');

-- ------------------------------------------------------------------ rule seeds: all IN_REVIEW until a tax expert approves them
CREATE FUNCTION seed_rule(p_code text, p_name text, p_cat text, p_kind text, p_from date, p_to date, p_ref text, p_src text,
                          p_params jsonb, p_tests jsonb, p_note text DEFAULT NULL, p_applies text DEFAULT 'All taxpayers') RETURNS void AS $$
DECLARE rid uuid;
BEGIN
    INSERT INTO tax_rules (code, name, category, kind) VALUES (p_code, p_name, p_cat, p_kind) ON CONFLICT (code) DO NOTHING;
    SELECT id INTO rid FROM tax_rules WHERE code = p_code;
    INSERT INTO tax_rule_versions (rule_id, version_no, effective_from, effective_to, applies_to, legal_reference, official_source,
                                   change_note, parameters, test_cases, status)
    VALUES (rid, (SELECT count(*) + 1 FROM tax_rule_versions WHERE rule_id = rid), p_from, p_to, p_applies, p_ref, p_src, p_note,
            p_params, p_tests, 'IN_REVIEW');
END $$ LANGUAGE plpgsql;

-- GST
SELECT seed_rule('GST.RATES','GST rate slabs','GST','LIST','2017-07-01','2025-09-21','CGST Act s.9; rate notifications','CBIC rate notifications (1/2017-CT(Rate) as amended)',
 '{"items":[{"rate":"0","description":"Nil / exempt"},{"rate":"0.1","description":"Merchant export"},{"rate":"0.25","description":"Rough diamonds / precious stones"},{"rate":"1.5","description":"Cut and polished diamonds"},{"rate":"3","description":"Gold, silver, jewellery"},{"rate":"5","description":"Lower rate"},{"rate":"12","description":"Standard rate"},{"rate":"18","description":"Standard rate"},{"rate":"28","description":"Demerit rate"}]}',
 '[{"input":{"key":"rate","value":"12"},"expect":"Standard rate","field":"description"}]');
SELECT seed_rule('GST.RATES','GST rate slabs','GST','LIST','2025-09-22',NULL,'CGST Act s.9; GST Council 56th meeting','CBIC rate notifications effective 22-Sep-2025',
 '{"items":[{"rate":"0","description":"Nil / exempt"},{"rate":"0.1","description":"Merchant export"},{"rate":"0.25","description":"Rough diamonds / precious stones"},{"rate":"1.5","description":"Cut and polished diamonds"},{"rate":"3","description":"Gold, silver, jewellery"},{"rate":"5","description":"Merit rate"},{"rate":"18","description":"Standard rate"},{"rate":"28","description":"Demerit rate (limited goods)"},{"rate":"40","description":"Special demerit rate"}]}',
 '[{"input":{"key":"rate","value":"40"},"expect":"Special demerit rate","field":"description"}]','12% merged into 5% and 18%; 40% introduced. Check which goods still carry 28%.');
SELECT seed_rule('GST.LIMITS','GST limits and thresholds','GST','VALUES','2024-08-01',NULL,'CGST Rules 46, 59, 80, 138; Notif. 12/2024-CT, 15/2025-CT','CBIC notifications',
 '{"b2cLargeInvoice":"100000","ewayBillValue":"50000","einvoiceTurnover":"50000000","gstr9Turnover":"20000000","gstr9cTurnover":"50000000","qrmpTurnover":"50000000","hsnDigitsSmall":"4","hsnDigitsLarge":"6","hsnTurnover":"50000000"}',
 '[{"input":{"field":"b2cLargeInvoice"},"expect":"100000"},{"input":{"field":"gstr9Turnover"},"expect":"20000000"}]','B2C large limit and HSN digits were not confirmed online on 24-Dec-2026; verify against the notification.');
SELECT seed_rule('GST.INTEREST','Interest on late GST and excess ITC','GST','VALUES','2017-07-01',NULL,'CGST Act s.50(1), 50(3)','CGST Act; Notif. 13/2017-CT',
 '{"latePayment":"18","excessItcUsed":"18"}','[{"input":{"field":"latePayment"},"expect":"18"}]','s.50(3) allows up to 24%; notified rate believed to be 18% since 2022. Verify.');
SELECT seed_rule('GST.LATE_FEE','Late fee for GSTR-1 and GSTR-3B','GST','VALUES','2021-06-01',NULL,'CGST Act s.47; Notif. 19 and 20/2021-CT','CBIC notifications',
 '{"perDay":"50","perDayNil":"20","capNil":"500","capUpTo1_5Cr":"2000","capUpTo5Cr":"5000","capAbove5Cr":"10000"}','[{"input":{"field":"perDay"},"expect":"50"},{"input":{"field":"capAbove5Cr"},"expect":"10000"}]','Combined CGST + SGST.');
SELECT seed_rule('GST.ITC','Input tax credit conditions','GST','VALUES','2022-10-01',NULL,'CGST Act s.16(2), 16(4); Rule 37','CGST Act and Rules',
 '{"supplierPaymentDays":"180","claimCutoffMonth":"11","claimCutoffDay":"30"}','[{"input":{"field":"supplierPaymentDays"},"expect":"180"}]','Credit for a year can be claimed until 30 November of the next year, or the annual return if earlier.');

-- Due dates: monthOffset after the period end; march* applies when the period ends in March; overrides hold extensions by period end
SELECT seed_rule('DUE.GSTR1.MONTHLY','GSTR-1 (monthly)','DUE_DATE','DUE_DATE','2020-11-10',NULL,'Notif. 83/2020-CT','CBIC','{"monthOffset":"1","day":"11","overrides":[]}','[{"input":{"periodEnd":"2026-11-30"},"expect":"2026-12-11"}]');
SELECT seed_rule('DUE.GSTR1.QUARTERLY','GSTR-1 (quarterly)','DUE_DATE','DUE_DATE','2021-01-01',NULL,'Notif. 83/2020-CT','CBIC','{"monthOffset":"1","day":"13","overrides":[]}','[{"input":{"periodEnd":"2026-12-31"},"expect":"2027-01-13"}]');
SELECT seed_rule('DUE.GSTR3B.MONTHLY','GSTR-3B (monthly)','DUE_DATE','DUE_DATE','2021-01-01',NULL,'Rule 61(1)(i)','CBIC','{"monthOffset":"1","day":"20","overrides":[{"periodEnd":"2026-03-31","dueDate":"2026-04-21","reason":"Notif. 01/2026-CT"}]}','[{"input":{"periodEnd":"2026-11-30"},"expect":"2026-12-20"},{"input":{"periodEnd":"2026-03-31"},"expect":"2026-04-21"}]');
SELECT seed_rule('DUE.GSTR3B.QUARTERLY.A','GSTR-3B (quarterly, 22nd states)','DUE_DATE','DUE_DATE','2021-01-01',NULL,'Rule 61(1)(ii)','CBIC','{"monthOffset":"1","day":"22","overrides":[]}','[{"input":{"periodEnd":"2026-12-31"},"expect":"2027-01-22"}]',NULL,'States 22-24, 26, 27, 29-37');
SELECT seed_rule('DUE.GSTR3B.QUARTERLY.B','GSTR-3B (quarterly, 24th states)','DUE_DATE','DUE_DATE','2021-01-01',NULL,'Rule 61(1)(ii)','CBIC','{"monthOffset":"1","day":"24","overrides":[]}','[{"input":{"periodEnd":"2026-12-31"},"expect":"2027-01-24"}]',NULL,'All other states');
SELECT seed_rule('DUE.CMP08','CMP-08 (composition, quarterly)','DUE_DATE','DUE_DATE','2019-04-01',NULL,'Rule 62(1)(i)','CBIC','{"monthOffset":"1","day":"18","overrides":[]}','[{"input":{"periodEnd":"2026-12-31"},"expect":"2027-01-18"}]');
SELECT seed_rule('DUE.GSTR4','GSTR-4 (composition, annual)','DUE_DATE','DUE_DATE','2024-07-10',NULL,'Rule 62(1); Notif. 12/2024-CT','CBIC','{"monthOffset":"3","day":"30","overrides":[]}','[{"input":{"periodEnd":"2026-03-31"},"expect":"2026-06-30"}]');
SELECT seed_rule('DUE.GSTR9','GSTR-9 / 9C (annual return)','DUE_DATE','DUE_DATE','2017-07-01',NULL,'CGST Act s.44; Rule 80','CBIC','{"monthOffset":"9","day":"31","overrides":[]}','[{"input":{"periodEnd":"2026-03-31"},"expect":"2026-12-31"}]');
SELECT seed_rule('DUE.TDS.PAYMENT','TDS / TCS deposit','DUE_DATE','DUE_DATE','2010-04-01',NULL,'Rule 30 (1962); Income-tax Rules 2026','Income Tax Department','{"monthOffset":"1","day":"7","marchMonthOffset":"1","marchDay":"30","overrides":[]}','[{"input":{"periodEnd":"2026-11-30"},"expect":"2026-12-07"},{"input":{"periodEnd":"2027-03-31"},"expect":"2027-04-30"}]','March deposit by 30 April applies to TDS; TCS for March is due 7 April. Verify under the 2026 Rules.');
SELECT seed_rule('DUE.TDS.STATEMENT','Quarterly TDS statement','DUE_DATE','DUE_DATE','2016-06-01',NULL,'Rule 31A (1962); Rule 219 (2026)','Income Tax Department','{"monthOffset":"1","day":"31","marchMonthOffset":"2","marchDay":"31","overrides":[]}','[{"input":{"periodEnd":"2026-12-31"},"expect":"2027-01-31"},{"input":{"periodEnd":"2027-03-31"},"expect":"2027-05-31"}]');
SELECT seed_rule('DUE.TCS.STATEMENT','Quarterly TCS statement','DUE_DATE','DUE_DATE','2010-04-01','2026-03-31','Rule 31AA (1962)','Income Tax Department','{"monthOffset":"1","day":"15","overrides":[]}','[{"input":{"periodEnd":"2025-12-31"},"expect":"2026-01-15"}]');
SELECT seed_rule('DUE.TCS.STATEMENT','Quarterly TCS statement','DUE_DATE','DUE_DATE','2026-04-01',NULL,'Income-tax Rules 2026','Income Tax Department','{"monthOffset":"1","day":"31","marchMonthOffset":"2","marchDay":"31","overrides":[]}','[{"input":{"periodEnd":"2026-06-30"},"expect":"2026-07-31"}]','Aligned with TDS statements from 1 April 2026.');
SELECT seed_rule('DUE.ADVANCE_TAX','Advance tax instalments','DUE_DATE','LIST','2016-06-01',NULL,'s.211 (1961 Act); corresponding section of the 2025 Act','Income Tax Department','{"items":[{"instalment":"1","month":"6","day":"15","cumulativePercent":"15","safePercent":"12","months":"3"},{"instalment":"2","month":"9","day":"15","cumulativePercent":"45","safePercent":"36","months":"3"},{"instalment":"3","month":"12","day":"15","cumulativePercent":"75","safePercent":"75","months":"3"},{"instalment":"4","month":"3","day":"15","cumulativePercent":"100","safePercent":"100","months":"1"}]}','[{"input":{"key":"instalment","value":"3"},"expect":"75","field":"cumulativePercent"}]');
SELECT seed_rule('DUE.ITR.GENERAL','Income tax return: no business income','DUE_DATE','DUE_DATE','2018-04-01',NULL,'s.139(1) (1961); s.263 (2025)','Income Tax Department','{"monthOffset":"4","day":"31","overrides":[]}','[{"input":{"periodEnd":"2026-03-31"},"expect":"2026-07-31"}]','One source reported 15 August 2026 for AY 2026-27. Add an override if the extension is confirmed.');
SELECT seed_rule('DUE.ITR.BUSINESS','Income tax return: business, no audit','DUE_DATE','DUE_DATE','2025-04-01',NULL,'s.139(1) as amended by Finance Act 2026','Income Tax Department','{"monthOffset":"5","day":"31","overrides":[]}','[{"input":{"periodEnd":"2026-03-31"},"expect":"2026-08-31"}]');
SELECT seed_rule('DUE.ITR.AUDIT','Income tax return: audit cases and companies','DUE_DATE','DUE_DATE','2020-04-01',NULL,'s.139(1) (1961); s.263 (2025)','Income Tax Department','{"monthOffset":"7","day":"31","overrides":[]}','[{"input":{"periodEnd":"2026-03-31"},"expect":"2026-10-31"}]','One source reports an extension to 21-Nov-2026 for AY 2026-27 without a circular number. Add an override if confirmed.');
SELECT seed_rule('DUE.TAX_AUDIT','Tax audit report (3CA/3CB-3CD)','DUE_DATE','DUE_DATE','2020-04-01',NULL,'s.44AB (1961) and the 2025 Act equivalent','Income Tax Department','{"monthOffset":"6","day":"30","overrides":[]}','[{"input":{"periodEnd":"2026-03-31"},"expect":"2026-09-30"}]','One source reports 21-Oct-2026 for AY 2026-27. Add an override if confirmed.');

-- Income tax (rates by financial year / tax year)
SELECT seed_rule('IT.NEW.SLABS','New regime slabs','INCOME_TAX','SLAB_TAX','2025-04-01',NULL,'s.115BAC(1A) (1961); s.202 (2025)','Finance Act 2025; unchanged by Finance Act 2026',
 '{"slabs":[{"upTo":"400000","rate":"0"},{"upTo":"800000","rate":"5"},{"upTo":"1200000","rate":"10"},{"upTo":"1600000","rate":"15"},{"upTo":"2000000","rate":"20"},{"upTo":"2400000","rate":"25"},{"upTo":"","rate":"30"}]}',
 '[{"input":{"amount":"1200000"},"expect":"60000.00"},{"input":{"amount":"2400000"},"expect":"300000.00"},{"input":{"amount":"3000000"},"expect":"480000.00"}]',NULL,'Individuals, HUF, AOP, BOI');
SELECT seed_rule('IT.OLD.SLABS.GENERAL','Old regime slabs (below 60)','INCOME_TAX','SLAB_TAX','2020-04-01',NULL,'Finance Act, First Schedule','Finance Acts','{"slabs":[{"upTo":"250000","rate":"0"},{"upTo":"500000","rate":"5"},{"upTo":"1000000","rate":"20"},{"upTo":"","rate":"30"}]}','[{"input":{"amount":"1000000"},"expect":"112500.00"}]',NULL,'Individuals below 60, HUF');
SELECT seed_rule('IT.OLD.SLABS.SENIOR','Old regime slabs (60 to 79)','INCOME_TAX','SLAB_TAX','2020-04-01',NULL,'Finance Act, First Schedule','Finance Acts','{"slabs":[{"upTo":"300000","rate":"0"},{"upTo":"500000","rate":"5"},{"upTo":"1000000","rate":"20"},{"upTo":"","rate":"30"}]}','[{"input":{"amount":"1000000"},"expect":"110000.00"}]',NULL,'Resident senior citizens');
SELECT seed_rule('IT.OLD.SLABS.SUPER_SENIOR','Old regime slabs (80 and above)','INCOME_TAX','SLAB_TAX','2020-04-01',NULL,'Finance Act, First Schedule','Finance Acts','{"slabs":[{"upTo":"500000","rate":"0"},{"upTo":"1000000","rate":"20"},{"upTo":"","rate":"30"}]}','[{"input":{"amount":"1000000"},"expect":"100000.00"}]',NULL,'Resident super senior citizens');
SELECT seed_rule('IT.NEW.LIMITS','New regime rebate and standard deduction','INCOME_TAX','VALUES','2025-04-01',NULL,'s.87A, 16(ia) (1961); s.156 (2025)','Finance Act 2025','{"rebateIncomeLimit":"1200000","rebateMax":"60000","rebateMarginalRelief":"yes","standardDeduction":"75000"}','[{"input":{"field":"rebateMax"},"expect":"60000"}]',NULL,'Resident individuals');
SELECT seed_rule('IT.OLD.LIMITS','Old regime rebate and deductions','INCOME_TAX','VALUES','2020-04-01',NULL,'s.87A, 16(ia), Chapter VI-A (1961) and 2025 Act equivalents','Finance Acts','{"rebateIncomeLimit":"500000","rebateMax":"12500","rebateMarginalRelief":"no","standardDeduction":"50000","limit80C":"150000","limit80CCD1B":"50000","limit80D":"25000","limit80DSenior":"50000","limit80TTA":"10000","limit80TTB":"50000","homeLoanInterest":"200000"}','[{"input":{"field":"limit80C"},"expect":"150000"}]');
SELECT seed_rule('IT.SURCHARGE.INDIVIDUAL','Surcharge: individuals and HUF','INCOME_TAX','LIST','2023-04-01',NULL,'Finance Act, First Schedule','Finance Acts','{"items":[{"above":"5000000","rate":"10","newRegimeRate":"10","specialIncomeRate":"10"},{"above":"10000000","rate":"15","newRegimeRate":"15","specialIncomeRate":"15"},{"above":"20000000","rate":"25","newRegimeRate":"25","specialIncomeRate":"15"},{"above":"50000000","rate":"37","newRegimeRate":"25","specialIncomeRate":"15"}]}','[{"input":{"key":"above","value":"50000000"},"expect":"25","field":"newRegimeRate"}]');
SELECT seed_rule('IT.CESS','Health and education cess','INCOME_TAX','VALUES','2018-04-01',NULL,'Finance Act','Finance Acts','{"rate":"4"}','[{"input":{"field":"rate"},"expect":"4"}]');
SELECT seed_rule('IT.CAPITAL_GAINS','Capital gains rates','INCOME_TAX','VALUES','2024-07-23',NULL,'s.111A, 112, 112A (1961); s.196-198 (2025)','Finance (No. 2) Act 2024','{"stcgEquityRate":"20","ltcgEquityRate":"12.5","ltcgEquityExempt":"125000","ltcgOtherRate":"12.5"}','[{"input":{"field":"ltcgEquityExempt"},"expect":"125000"}]','Not covered by the pages checked on 24-Dec-2026. The 20% with indexation option for older land and buildings is not included.');
SELECT seed_rule('IT.FIRM','Firms and LLPs','INCOME_TAX','VALUES','2020-04-01',NULL,'Finance Act, First Schedule','Finance Acts','{"rate":"30","surchargeAbove":"10000000","surchargeRate":"12"}','[{"input":{"field":"rate"},"expect":"30"}]',NULL,'Partnership firms, LLPs');
SELECT seed_rule('IT.COMPANY','Domestic companies','INCOME_TAX','VALUES','2025-04-01',NULL,'Finance Act; s.115BAA (1961); s.200-201 (2025)','Finance Acts','{"normalRate":"30","smallRate":"25","smallTurnoverLimit":"4000000000","concessionalRate":"22","concessionalSurcharge":"10","surcharge1Above":"10000000","surcharge1Rate":"7","surcharge2Above":"100000000","surcharge2Rate":"12"}','[{"input":{"field":"concessionalRate"},"expect":"22"}]','The base year for the 400 crore turnover test differs between sources. MAT is not computed.','Domestic companies');
SELECT seed_rule('IT.INTEREST','Interest and late filing fee','INCOME_TAX','VALUES','2017-04-01',NULL,'s.234A, 234B, 234C, 234F (1961) and 2025 Act equivalents','Income-tax Act','{"lateFilingMonthly":"1","advanceTaxShortfallMonthly":"1","deferralMonthly":"1","advanceTaxMinimum":"10000","advanceTaxSafePercent":"90","lateFee":"5000","lateFeeSmall":"1000","lateFeeSmallIncome":"500000"}','[{"input":{"field":"lateFee"},"expect":"5000"}]');

-- TDS: one rule per nature of payment; the section changes with the new Act from 1 April 2026
CREATE FUNCTION seed_tds(p_code text, p_name text, p_old text, p_new text, p_ind text, p_oth text, p_single text, p_year text, p_basis text, p_test jsonb, p_note text DEFAULT NULL) RETURNS void AS $$
DECLARE pr jsonb := jsonb_build_object('rateIndividual',p_ind,'rateOther',p_oth,'thresholdSingle',p_single,'thresholdYear',p_year,'basis',p_basis,'noPanRate','20');
BEGIN
    PERFORM seed_rule(p_code,p_name,'TDS','RATE_THRESHOLD','2025-04-01','2026-03-31','s.'||p_old||' of the Income-tax Act 1961','Finance Act 2025', pr || jsonb_build_object('section',p_old,'form','26Q'), p_test, p_note);
    PERFORM seed_rule(p_code,p_name,'TDS','RATE_THRESHOLD','2026-04-01',NULL,'s.'||p_new||' of the Income-tax Act 2025 (was s.'||p_old||')','Income-tax Act 2025', pr || jsonb_build_object('section',p_new,'form','140'), p_test, COALESCE(p_note,'')||' Rate cross-checked on two secondary charts, not on the official one. Add the four-digit payment code.');
END $$ LANGUAGE plpgsql;
SELECT seed_tds('TDS.CONTRACTOR','Contractors','194C','393(1) Sl.6(i)','1','2','30000','100000','WHOLE','[{"input":{"amount":"50000","yearToDate":"0","payee":"INDIVIDUAL"},"expect":"500.00"},{"input":{"amount":"25000","yearToDate":"0","payee":"OTHER"},"expect":"0.00"}]');
SELECT seed_tds('TDS.PROFESSIONAL','Professional fees','194J(b)','393(1) Sl.6(iii)','10','10','','50000','WHOLE','[{"input":{"amount":"60000","yearToDate":"0","payee":"OTHER"},"expect":"6000.00"},{"input":{"amount":"50000","yearToDate":"0","payee":"OTHER"},"expect":"0.00"}]');
SELECT seed_tds('TDS.TECHNICAL','Technical services, call centres','194J(a)','393(1) Sl.6(iii)','2','2','','50000','WHOLE','[{"input":{"amount":"100000","yearToDate":"0","payee":"OTHER"},"expect":"2000.00"}]');
SELECT seed_tds('TDS.DIRECTOR','Director fees (not salary)','194J(ba)','393(1) Sl.6(iii)','10','10','','0','WHOLE','[{"input":{"amount":"10000","yearToDate":"0","payee":"INDIVIDUAL"},"expect":"1000.00"}]');
SELECT seed_tds('TDS.COMMISSION','Commission and brokerage','194H','393(1) Sl.1(ii)','2','2','','20000','WHOLE','[{"input":{"amount":"30000","yearToDate":"0","payee":"INDIVIDUAL"},"expect":"600.00"}]');
SELECT seed_tds('TDS.RENT.BUILDING','Rent: land, building, furniture','194I(b)','393(1) Sl.2(ii)','10','10','50000','','WHOLE','[{"input":{"amount":"60000","yearToDate":"0","payee":"OTHER"},"expect":"6000.00"},{"input":{"amount":"50000","yearToDate":"0","payee":"OTHER"},"expect":"0.00"}]','Threshold is per month or part of a month; enter one month per payment line.');
SELECT seed_tds('TDS.RENT.PLANT','Rent: plant and machinery','194I(a)','393(1) Sl.2(ii)','2','2','50000','','WHOLE','[{"input":{"amount":"60000","yearToDate":"0","payee":"OTHER"},"expect":"1200.00"}]','Threshold is per month or part of a month.');
SELECT seed_tds('TDS.INTEREST','Interest (other than securities, non-bank payer)','194A','393(1) Sl.5(iii)','10','10','','10000','WHOLE','[{"input":{"amount":"15000","yearToDate":"0","payee":"INDIVIDUAL"},"expect":"1500.00"}]');
SELECT seed_tds('TDS.PROPERTY','Purchase of immovable property','194-IA','393(1) Sl.3(i)','1','1','4999999.99','','WHOLE','[{"input":{"amount":"5000000","yearToDate":"0","payee":"INDIVIDUAL"},"expect":"50000.00"}]','Reported in the challan-cum-statement (26QB / Form 141), not in the quarterly statement.');
SELECT seed_tds('TDS.GOODS','Purchase of goods','194Q','393(1) Sl.8(ii)','0.1','0.1','','5000000','EXCESS','[{"input":{"amount":"6000000","yearToDate":"0","payee":"OTHER"},"expect":"1000.00"}]','Only when the buyer''s turnover exceeded Rs 10 crore in the previous year. No-PAN rate is 5%.');
SELECT seed_tds('TDS.PARTNER','Payments to partners','194T','393(3) Sl.7','10','10','','20000','WHOLE','[{"input":{"amount":"50000","yearToDate":"0","payee":"INDIVIDUAL"},"expect":"5000.00"}]');
SELECT seed_tds('TDS.PERQUISITE','Business benefits and perquisites','194R','393(1) Sl.8(iv)','10','10','','20000','WHOLE','[{"input":{"amount":"25000","yearToDate":"0","payee":"OTHER"},"expect":"2500.00"}]');
SELECT seed_tds('TDS.DIVIDEND','Dividend','194','393(1) Sl.7','10','10','','10000','WHOLE','[{"input":{"amount":"15000","yearToDate":"0","payee":"INDIVIDUAL"},"expect":"1500.00"}]','Sources disagree on whether the threshold covers payees other than individuals.');
SELECT seed_rule('TDS.LATE','Late TDS interest and fee','TDS','VALUES','2012-07-01',NULL,'s.201(1A), 234E (1961) and 2025 Act equivalents','Income-tax Act','{"lateDeductionMonthly":"1","latePaymentMonthly":"1.5","lateStatementPerDay":"200"}','[{"input":{"field":"latePaymentMonthly"},"expect":"1.5"}]','Not confirmed online on 24-Dec-2026.');

CREATE FUNCTION seed_tcs(p_code text, p_name text, p_rate text, p_single text, p_basis text, p_paycode text, p_test jsonb, p_note text DEFAULT NULL) RETURNS void AS $$
BEGIN
    PERFORM seed_rule(p_code,p_name,'TCS','RATE_THRESHOLD','2026-04-01',NULL,'s.394 of the Income-tax Act 2025 (was s.206C)','Income-tax Act 2025; Finance Act 2026',
     jsonb_build_object('rateIndividual',p_rate,'rateOther',p_rate,'thresholdSingle',p_single,'thresholdYear','','basis',p_basis,'noPanRate','5','section','394','form','143','paymentCode',p_paycode), p_test, COALESCE(p_note,'Rate from a secondary chart dated 9-Apr-2026.'));
END $$ LANGUAGE plpgsql;
SELECT seed_tcs('TCS.SCRAP','Sale of scrap','2','','WHOLE','1073','[{"input":{"amount":"100000","yearToDate":"0","payee":"OTHER"},"expect":"2000.00"}]');
SELECT seed_tcs('TCS.LIQUOR','Alcoholic liquor','2','','WHOLE','1068','[{"input":{"amount":"100000","yearToDate":"0","payee":"OTHER"},"expect":"2000.00"}]');
SELECT seed_tcs('TCS.TIMBER','Timber and forest produce','2','','WHOLE','1070','[{"input":{"amount":"100000","yearToDate":"0","payee":"OTHER"},"expect":"2000.00"}]');
SELECT seed_tcs('TCS.MINERALS','Coal, lignite, iron ore','2','','WHOLE','1074','[{"input":{"amount":"100000","yearToDate":"0","payee":"OTHER"},"expect":"2000.00"}]');
SELECT seed_tcs('TCS.VEHICLE','Motor vehicles above Rs 10 lakh','1','1000000','WHOLE','1075','[{"input":{"amount":"1500000","yearToDate":"0","payee":"INDIVIDUAL"},"expect":"15000.00"}]');
SELECT seed_tcs('TCS.TOUR','Overseas tour packages','2','','WHOLE','1088','[{"input":{"amount":"200000","yearToDate":"0","payee":"INDIVIDUAL"},"expect":"4000.00"}]');
SELECT seed_tcs('TCS.LEASE','Parking, toll, mining and quarrying','2','','WHOLE','1090','[{"input":{"amount":"100000","yearToDate":"0","payee":"OTHER"},"expect":"2000.00"}]');

-- Depreciation
SELECT seed_rule('DEP.INCOME_TAX','Income tax depreciation blocks','DEPRECIATION','LIST','2017-04-01',NULL,'s.32 and Rule 5, Appendix I (1961) and 2025 Act equivalents','Income Tax Department','{"halfRateBelowDays":"180","items":[{"block":"BUILDING_RESIDENTIAL","label":"Residential buildings","rate":"5"},{"block":"BUILDING","label":"Other buildings","rate":"10"},{"block":"FURNITURE","label":"Furniture and fittings","rate":"10"},{"block":"PLANT","label":"Plant and machinery, office equipment","rate":"15"},{"block":"VEHICLE","label":"Motor cars (own use)","rate":"15"},{"block":"VEHICLE_HIRE","label":"Vehicles used for hire","rate":"30"},{"block":"COMPUTER","label":"Computers and software","rate":"40"},{"block":"INTANGIBLE","label":"Intangible assets (not goodwill)","rate":"25"}]}','[{"input":{"key":"block","value":"COMPUTER"},"expect":"40","field":"rate"}]');
SELECT seed_rule('DEP.COMPANIES_ACT','Useful lives (Companies Act, Schedule II)','DEPRECIATION','LIST','2014-04-01',NULL,'Companies Act 2013, Schedule II','Ministry of Corporate Affairs','{"residualPercent":"5","items":[{"block":"BUILDING_RESIDENTIAL","label":"Buildings (RCC)","years":"60"},{"block":"BUILDING","label":"Factory buildings","years":"30"},{"block":"FURNITURE","label":"Furniture and fittings","years":"10"},{"block":"PLANT","label":"Plant and machinery","years":"15"},{"block":"VEHICLE","label":"Motor cars","years":"8"},{"block":"VEHICLE_HIRE","label":"Vehicles used for hire","years":"6"},{"block":"COMPUTER","label":"Computers","years":"3"},{"block":"INTANGIBLE","label":"Intangible assets (by estimate)","years":"10"}]}','[{"input":{"key":"block","value":"FURNITURE"},"expect":"10","field":"years"}]');
DROP FUNCTION seed_tds; DROP FUNCTION seed_tcs; DROP FUNCTION seed_rule;

-- The old GST rate table is replaced by rule GST.RATES. Approvals already given are not carried over because the
-- rule versions cover the whole list, not single rates.
DROP TABLE gst_rate_slabs;
UPDATE permissions SET module = 'platform' WHERE code = 'TAX_RULES_WRITE';

-- Time of supply (CGST Act s.14): when a rate changes, two of supply, invoice and payment dates decide the rate.
ALTER TABLE invoices ADD COLUMN supply_date DATE;
ALTER TABLE invoices ADD COLUMN advance_received_on DATE;

-- Facts that decide which returns and rates apply to a client.
CREATE TABLE client_tax_profiles (
    client_id           UUID PRIMARY KEY REFERENCES clients (id),
    organisation_id     UUID NOT NULL REFERENCES organisations (id),
    business_income     BOOLEAN NOT NULL DEFAULT TRUE,
    tax_audit           BOOLEAN NOT NULL DEFAULT FALSE,
    tds_applicable      BOOLEAN NOT NULL DEFAULT FALSE,
    tcs_applicable      BOOLEAN NOT NULL DEFAULT FALSE,
    advance_tax         BOOLEAN NOT NULL DEFAULT TRUE,
    previous_turnover   NUMERIC(19,2),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);
SELECT app_isolate('client_tax_profiles');

-- Client portal logins: the user is tied to one client and holds only the portal permission.
ALTER TABLE users ADD COLUMN client_id UUID REFERENCES clients (id);
INSERT INTO permissions (id, code, module, description) VALUES (gen_random_uuid(), 'PORTAL_ACCESS', 'portal', 'Client portal: own documents, requests and returns');
INSERT INTO roles (id, code, name, description, system_role) VALUES (gen_random_uuid(), 'CLIENT_PORTAL', 'Client portal', 'Login for the client itself; sees only its own records', TRUE);
INSERT INTO role_permissions (role_id, permission_id) SELECT r.id, p.id FROM roles r JOIN permissions p ON p.code = 'PORTAL_ACCESS' WHERE r.code = 'CLIENT_PORTAL';
