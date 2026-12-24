-- Minimum alternate tax for companies and alternate minimum tax for others; presumptive percentages. All need a tax expert's approval.
CREATE FUNCTION seed_rule20(p_code text, p_name text, p_from date, p_to date, p_applies text, p_ref text, p_src text, p_note text, p_params jsonb, p_tests jsonb) RETURNS void AS $$
DECLARE rid uuid;
BEGIN
    INSERT INTO tax_rules (code, name, category, kind) VALUES (p_code, p_name, 'INCOME_TAX', 'VALUES') ON CONFLICT (code) DO NOTHING;
    SELECT id INTO rid FROM tax_rules WHERE code = p_code;
    INSERT INTO tax_rule_versions (rule_id, version_no, effective_from, effective_to, applies_to, legal_reference, official_source, change_note, parameters, test_cases, status)
    VALUES (rid, (SELECT count(*) + 1 FROM tax_rule_versions WHERE rule_id = rid), p_from, p_to, p_applies, p_ref, p_src, p_note, p_params, p_tests, 'IN_REVIEW');
END $$ LANGUAGE plpgsql;

SELECT seed_rule20('IT.MAT', 'Minimum alternate tax (companies)', '2025-04-01', '2026-03-31', 'Companies not under 115BAA or 115BAB', 's.115JB, 115JAA (1961 Act)', 'Income-tax Act 1961; ITR-6 for AY 2026-27',
 'Units in an IFSC pay 9%, which is not covered. Credit may be used for 15 assessment years.',
 '{"rate":"15","newCredit":"yes","normalCredit":"yes","concessionalCreditPercent":"0"}', '[{"input":{"field":"rate"},"expect":"15"}]');
SELECT seed_rule20('IT.MAT', 'Minimum alternate tax (companies)', '2026-04-01', NULL, 'Companies not under s.200 or s.201', 's.206(1), 206(3) (2025 Act) as amended by Finance Act 2026 s.59', 'Finance Act 2026',
 'A final tax from tax year 2026-27: no new credit. Old credit can be used only by a domestic company that opts for s.200 or s.201, up to 25% of the year''s tax. Whether that 25% is taken before or after surcharge and cess is not settled; the total is used here.',
 '{"rate":"14","newCredit":"no","normalCredit":"no","concessionalCreditPercent":"25"}', '[{"input":{"field":"rate"},"expect":"14"}]');
SELECT seed_rule20('IT.AMT', 'Alternate minimum tax (other than companies)', '2025-04-01', NULL, 'Persons claiming profit-linked deductions, not under the new regime', 's.115JC to 115JEE (1961 Act); s.206(2) (2025 Act)', 'Income-tax Acts',
 'The Rs 20 lakh limit does not apply to firms and LLPs. Co-operative societies (15%) and IFSC units (9%) are not covered. Credit may be used for 15 years.',
 '{"rate":"18.5","threshold":"2000000"}', '[{"input":{"field":"rate"},"expect":"18.5"},{"input":{"field":"threshold"},"expect":"2000000"}]');
SELECT seed_rule20('IT.PRESUMPTIVE', 'Presumptive income percentages', '2025-04-01', NULL, 'Small businesses and professionals', 's.44AD, 44ADA (1961 Act); s.58 (2025 Act)', 'Income-tax Acts; ITR-4 for AY 2026-27',
 'The section number in the 2025 Act was not checked against the Gazette.', '{"digital":"6","cash":"8","profession":"50"}', '[{"input":{"field":"digital"},"expect":"6"}]');
DROP FUNCTION seed_rule20;
