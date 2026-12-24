-- Corrections found by checking the starting rules against official texts on 24 December 2026.
-- Nothing is approved here. Each correction is a new version for a tax expert to review; an unapproved starting version it
-- replaces is closed with the reason. A version somebody approved stays in force until the correction is approved.
CREATE FUNCTION correct_rule(p_code text, p_start date, p_change jsonb, p_why text, p_source text, p_from date DEFAULT NULL, p_to date DEFAULT NULL, p_tests jsonb DEFAULT NULL) RETURNS void AS $$
DECLARE old tax_rule_versions; n int;
BEGIN
    SELECT v.* INTO STRICT old FROM tax_rule_versions v JOIN tax_rules r ON r.id = v.rule_id WHERE r.code = p_code AND v.effective_from = p_start AND v.drafted_by IS NULL AND v.version_no =
        (SELECT min(x.version_no) FROM tax_rule_versions x WHERE x.rule_id = v.rule_id AND x.effective_from = p_start AND x.drafted_by IS NULL);
    SELECT max(version_no) + 1 INTO n FROM tax_rule_versions WHERE rule_id = old.rule_id;
    INSERT INTO tax_rule_versions (rule_id, version_no, effective_from, effective_to, applies_to, legal_reference, official_source, change_note, parameters, test_cases, status)
    VALUES (old.rule_id, n, coalesce(p_from, old.effective_from), coalesce(p_to, old.effective_to), old.applies_to, old.legal_reference, p_source, p_why, old.parameters || p_change, coalesce(p_tests, old.test_cases), 'IN_REVIEW');
    UPDATE tax_rule_versions SET status = 'REJECTED', review_comment = 'Replaced by version ' || n || '. ' || p_why WHERE id = old.id AND status = 'IN_REVIEW';
END $$ LANGUAGE plpgsql;

-- Dates the government extended
SELECT correct_rule('DUE.ITR.AUDIT', '2020-04-01', '{"overrides":[{"periodEnd":"2025-03-31","dueDate":"2025-12-10","reason":"CBDT Circular 15/2025"},{"periodEnd":"2026-03-31","dueDate":"2026-11-21","reason":"CBDT Circular 7/2026"}]}',
 'Adds the extended dates for the years ended March 2025 and March 2026. Transfer pricing cases are due on 30 November and are not covered.', 'CBDT Circular 7/2026 of 28 September 2026; CBDT Circular 15/2025',
 p_tests => '[{"input":{"periodEnd":"2026-03-31"},"expect":"2026-11-21"},{"input":{"periodEnd":"2027-03-31"},"expect":"2027-10-31"}]');
SELECT correct_rule('DUE.TAX_AUDIT', '2020-04-01', '{"overrides":[{"periodEnd":"2025-03-31","dueDate":"2025-11-10","reason":"CBDT Circular 15/2025"},{"periodEnd":"2026-03-31","dueDate":"2026-10-21","reason":"CBDT Circular 7/2026"}]}',
 'Adds the extended dates for the years ended March 2025 and March 2026.', 'CBDT Circular 7/2026 of 28 September 2026; CBDT Circular 15/2025',
 p_tests => '[{"input":{"periodEnd":"2026-03-31"},"expect":"2026-10-21"},{"input":{"periodEnd":"2027-03-31"},"expect":"2027-09-30"}]');
SELECT correct_rule('DUE.ITR.GENERAL', '2018-04-01', '{"overrides":[{"periodEnd":"2025-03-31","dueDate":"2025-09-16","reason":"CBDT Circulars 6/2025 and 12/2025"}]}',
 'Adds the extended date for the year ended March 2025.', 'CBDT Circulars 6/2025 and 12/2025',
 p_tests => '[{"input":{"periodEnd":"2025-03-31"},"expect":"2025-09-16"},{"input":{"periodEnd":"2026-03-31"},"expect":"2026-07-31"}]');
SELECT correct_rule('DUE.GSTR1.MONTHLY', '2020-11-10', '{"overrides":[{"periodEnd":"2024-12-31","dueDate":"2025-01-13","reason":"Notif. 01/2025-CT"}]}', 'Adds the extended date for December 2024.', 'Notifications 83/2020-CT and 01/2025-CT');
SELECT correct_rule('DUE.GSTR1.QUARTERLY', '2021-01-01', '{"overrides":[{"periodEnd":"2024-12-31","dueDate":"2025-01-15","reason":"Notif. 01/2025-CT"}]}', 'Adds the extended date for the quarter to December 2024.', 'Notifications 83/2020-CT and 01/2025-CT');
SELECT correct_rule('DUE.GSTR3B.MONTHLY', '2021-01-01', '{"overrides":[{"periodEnd":"2024-12-31","dueDate":"2025-01-22","reason":"Notif. 02/2025-CT"},{"periodEnd":"2025-09-30","dueDate":"2025-10-25","reason":"Notif. 17/2025-CT"},{"periodEnd":"2026-03-31","dueDate":"2026-04-21","reason":"Notif. 01/2026-CT"}]}',
 'Adds the extended dates for December 2024 and September 2025.', 'Rule 61, CGST Rules; Notifications 02/2025-CT, 17/2025-CT and 01/2026-CT');
SELECT correct_rule('DUE.GSTR3B.QUARTERLY.A', '2021-01-01', '{"overrides":[{"periodEnd":"2024-12-31","dueDate":"2025-01-24","reason":"Notif. 02/2025-CT"},{"periodEnd":"2025-09-30","dueDate":"2025-10-25","reason":"Notif. 17/2025-CT"}]}',
 'Adds the extended dates for the quarters to December 2024 and September 2025.', 'Rule 61, CGST Rules; Notifications 02/2025-CT and 17/2025-CT');
SELECT correct_rule('DUE.GSTR3B.QUARTERLY.B', '2021-01-01', '{"overrides":[{"periodEnd":"2024-12-31","dueDate":"2025-01-26","reason":"Notif. 02/2025-CT"},{"periodEnd":"2025-09-30","dueDate":"2025-10-25","reason":"Notif. 17/2025-CT"}]}',
 'Adds the extended dates for the quarters to December 2024 and September 2025.', 'Rule 61, CGST Rules; Notifications 02/2025-CT and 17/2025-CT');
SELECT correct_rule('DUE.TCS.STATEMENT', '2010-04-01', '{"marchMonthOffset":"2","marchDay":"15"}', 'The statement for January to March was due on 15 May, not 15 April.', 'Rule 31AA, Income-tax Rules 1962',
 p_tests => '[{"input":{"periodEnd":"2025-03-31"},"expect":"2025-05-15"},{"input":{"periodEnd":"2025-06-30"},"expect":"2025-07-15"}]');

-- GST: 28% ended on 31 January 2026; bricks and tiles have their own 12% rate from 22 September 2025
SELECT correct_rule('GST.RATES', '2025-09-22', jsonb_build_object('items', (SELECT jsonb_agg(x ORDER BY (x->>'rate')::numeric) FROM (SELECT x FROM tax_rule_versions v JOIN tax_rules r ON r.id = v.rule_id, jsonb_array_elements(v.parameters->'items') x
  WHERE r.code = 'GST.RATES' AND v.effective_from = '2025-09-22' AND x->>'rate' <> '28' UNION ALL SELECT '{"rate":"12","description":"Bricks and tiles only","onlyFor":["6815","69010010","69041000","69051000"]}') y)),
 'The 28% rate was removed for all goods from 1 February 2026. Bricks and tiles are taxed at 12%.', 'Notifications 14/2025-CT(Rate) and 19/2025-CT(Rate)', '2026-02-01');
SELECT correct_rule('GST.RATES', '2025-09-22', jsonb_build_object('items', (SELECT jsonb_agg(x ORDER BY (x->>'rate')::numeric) FROM (SELECT x FROM tax_rule_versions v JOIN tax_rules r ON r.id = v.rule_id, jsonb_array_elements(v.parameters->'items') x
  WHERE r.code = 'GST.RATES' AND v.effective_from = '2025-09-22' UNION ALL SELECT '{"rate":"12","description":"Bricks and tiles only","onlyFor":["6815","69010010","69041000","69051000"]}') y)),
 'Adds 12% for bricks and tiles. Ends on 31 January 2026, the last day of the 28% rate.', 'Notifications 14/2025-CT(Rate) and 19/2025-CT(Rate)', NULL, '2026-01-31');

-- TDS
SELECT correct_rule('TDS.DIVIDEND', '2025-04-01', '{"thresholdYearOthers":"0"}', 'The Rs 10,000 limit is only for a shareholder who is an individual and is not paid in cash. Tax is due on any dividend to others.', 's.194, Income-tax Act 1961, as amended by Finance Act 2025');
SELECT correct_rule('TDS.DIVIDEND', '2026-04-01', '{"thresholdYearOthers":"0"}', 'The Rs 10,000 limit is only for a shareholder who is an individual and is not paid in cash. Tax is due on any dividend to others.', 'Income-tax Act 2025, s.393(1) Sl.7 and s.393(4) Sl.10(f)');
SELECT correct_rule('TDS.GOODS', '2025-04-01', '{"noPanRate":"5"}', 'Without a PAN the rate is 5%, not 20%.', 's.206AA, Income-tax Act 1961');
SELECT correct_rule('TDS.GOODS', '2026-04-01', '{"noPanRate":"5"}', 'Without a PAN the rate is 5%, not 20%.', 'Income-tax Act 2025, s.397(2)(b)(i)(C)');
SELECT correct_rule('TDS.PROPERTY', '2025-04-01', '{"form":"26QB"}', 'Reported in Form 26QB, not 26Q.', 'Rule 31A, Income-tax Rules 1962');
SELECT correct_rule('TDS.PROPERTY', '2026-04-01', '{"form":"141"}', 'Reported in Form 141, Schedule B, within 30 days from the end of the month. Not part of Form 140.', 'Income-tax department, Form 141 questions and answers');
SELECT correct_rule('TDS.NR.DIVIDEND', '2026-04-01', '{"surchargeMax":"15"}', 'Surcharge on a dividend to a non-resident individual, family or body of persons stops at 15%.', 'Finance Act 2026, s.3(7), Table Sl. 4');
SELECT correct_rule('TDS.NR.CAPITAL_GAIN', '2026-04-01', '{"surchargeMax":"15"}', 'Surcharge on capital gains of a non-resident individual, family or body of persons stops at 15%.', 'Finance Act 2026, First Schedule, Part II');

-- TCS: one rule covers goods with different payment codes, so the code has to be chosen when the statement is prepared
SELECT correct_rule('TCS.LEASE', '2026-04-01', '{"paymentCode":""}', 'The payment code depends on the case: 1090 parking, 1091 toll plaza, 1092 mine or quarry.', 'Income-tax Act 2025, s.394; codes from commentary, confirm in the Form 143 utility');
SELECT correct_rule('TCS.TIMBER', '2026-04-01', '{"paymentCode":""}', 'The payment code depends on the case: 1070 timber under a forest lease, 1071 other timber, 1072 other forest produce under a lease.', 'Income-tax Act 2025, s.394; codes from commentary, confirm in the Form 143 utility');
SELECT correct_rule('TCS.TOUR', '2026-04-01', '{"paymentCode":""}', 'The payment code depends on the amount: 1088 up to Rs 10 lakh, 1089 above.', 'Income-tax Act 2025, s.394; codes from commentary, confirm in the Form 143 utility');
DROP FUNCTION correct_rule;
