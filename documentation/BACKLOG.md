# TAXPILOT AI — Backlog

Legend: **P1** Phase 1 carry-over · **P2** Phase 2 (accounting engine) · later phases summarised.

## Phase 1 — delivered 2026-11-21 (see PROGRESS.md)

## Phase 1 carry-over
- [x] CI pipeline (GitHub Actions: `mvn verify`, `npm test`, `npm run build`) (branch protection on `main` is a repository setting the owner must switch on)
- [x] Route-level code splitting (frontend bundle is ~1 MB)
- [x] Log each reveal of full PAN / bank number (access log), not only downloads
- [ ] Persist `Document` and other non-BaseEntity rows via `persist()` (currently `merge()`, functionally correct)
- [x] Add Mockito as a Java agent in the test JVM (JDK self-attach warning)
- [x] MFA (TOTP) enrolment and enforcement for ADMIN/PARTNER
- [x] Forgot-password flow (needs SMTP provider)
- [x] Rate limits shared by several servers (counted in PostgreSQL, no Redis needed)
- [x] Document versions (re-upload as new version of an existing document)
- [x] Client KYC checklist per entity type
- [x] Playwright end-to-end suite
- [x] Encryption-key rotation tooling

## Phase 2A — Accounting engine core (delivered 2026-11-21)
- [x] Accounting periods (monthly, open / closed, reopen with reason) per client and FY
- [x] Chart of accounts: groups and ledgers, parent-child, codes, standard Indian template (one template; per-entity variants later)
- [x] Opening balances via `OPENING` journals (same Dr = Cr rules)
- [x] Journal entries: draft → submit → approve → post; Dr = Cr enforced in engine **and** DB trigger
- [x] Posted journals immutable (DB-enforced); reversal entries through the same approval path
- [x] Idempotency-Key on journal create; repeated post is a no-op
- [x] General ledger, trial balance, P&L, balance sheet from posted entries only; CSV export
- [x] Dashboard: journals awaiting approval / posting, posted this month

## Phase 2B part 1 — delivered 2026-11-21
- [x] Organisation letterhead and approval policy (self-approval allowed or not; audited)
- [x] Customers / vendors; party sub-ledger on journal lines
- [x] Sales and purchase invoices with GST lines, rate master, RCM, ITC, numbering per GSTIN, duplicate detection
- [x] Bank statement import (CSV/XLS/XLSX; HDFC, ICICI, SBI, Axis, Kotak, generic), overlap protection,
      exact auto-matching, suggestions, manual match / exclude, draft journals, reconciliation statement, sign-off, discard

## Phase 2B part 2 — delivered 2026-11-21
- [x] Cash flow statement (indirect method) with per-ledger cash-flow category
- [x] Recurring journals; year-end close (P&L to retained earnings, year locked)
- [x] Comparison with the previous year (P&L, balance sheet)
- [x] PDF / Excel exports of every report on the letterhead (prepared by, generated at; audited)
- [x] Credit / debit notes against posted invoices; sales and purchase registers; receivable / payable ageing
- [x] Printable tax invoice / credit note / debit note (PDF)
- [x] Tax-expert review of the GST rate master (approve per slab, audited)

## Phase 2B — carried forward
- [x] Budget comparison
- [x] Cash book and bank book views; monthly / quarterly / half-yearly presets
- [x] Receipt / payment allocation to specific invoices (ageing currently allocates newest-first)
- [x] "Reviewed by" sign-off and version on exported reports
- [x] Bank import column-mapping screen for layouts the header detection cannot recognise
- [x] Background job runner with retries and a list of failed jobs (in PostgreSQL, no Redis needed)
- [x] Per-entity chart templates (individual, firm, company) and template versioning UI

## Phases 3 to 7 — built 2026-12-24
Items marked **[FC]** came from the [feature comparison](prd/FEATURE-COMPARISON.md).

**Platform**
- [x] CA firms with their own logins and data, separated by row-level security; limits, suspension, broadcast
- [x] Rules engine: versions, sources, effective dates, worked examples, maker-checker, impact list, audit **[FC]**
- [x] Only approved rules in final work; rule version recorded per calculation; time-of-supply rate selection
- [x] Notifications, web push, compliance calendar, tasks and reminders
- [x] Client portal: requests, uploads, return confirmation **[FC]**

**GST**
- [x] GSTR-1, GSTR-3B, GSTR-9; GSTR-2B matching; IMS record; credit eligibility; challans **[FC]**
- [x] E-invoice and e-way bill files; notices **[FC]**
- [ ] Validate the GSTR-1 file in the government's offline tool with real data
- [x] Exports and SEZ supplies (zero-rated) as their own category
- [x] Rules 42 and 43 reversals calculated instead of entered

**Income tax, TDS and TCS**
- [x] Computation with regime comparison; AIS/26AS/Form 16 lines; tax audit working; 1961 and 2025 Acts **[FC]**
- [x] TDS/TCS deduction, deposit and quarterly statement; fixed assets with both depreciation methods **[FC]**
- [x] MAT and AMT; capital loss set-off; business loss against special-rate gains
- [x] ITR-1 and ITR-4 draft files, checked against the published schema. Upload needs a software ID from the department
- [ ] ITR-2, ITR-3, ITR-5, ITR-6 and ITR-7 files
- [x] TDS text files for Forms 138, 140 and 144 (tax year 2026-27 onward)
- [ ] Try the TDS files in the File Validation Utility with a real challan (.csi) file
- [ ] Form 138 for the last quarter (salary details): the layout is not published yet. TCS file, government deductors, correction statements
- [ ] Form 141 for tax on property purchases
- [ ] Rules not yet present: TCS on foreign remittance, luxury goods and tendu leaves; transfer pricing dates; single advance tax
      instalment for presumptive taxpayers; new fees of the 2026 Act; indexation choice for land and buildings bought before 23 July 2024
- [ ] Balance sheet and profit and loss in the Schedule III format; Form 130; payslips, PF and ESI
- [x] Salary TDS and payments to non-residents
- [x] CMA data **[FC]** (low priority)

**Books**
- [x] Items, stock at weighted average, closing entry, bulk GST rate change; budgets **[FC]**
- [x] Tally XML import; text PDF bank statements **[FC]**
- [x] Scanned PDF statements and invoice scanning (OCR)

**Assistant**
- [x] Questions and notice drafts with identifiers removed; off by default; cannot change anything
- [x] AI team: four specialists (accounting, GST, income tax & TDS, audit) and a coordinator. Fixed checks work without a key;
      the discussion needs one. The plan named nine agents. Bill reading, matching, receivables and payables work as fixed programs
      in their own screens instead of as separate agents.
- [ ] First run of the assistant and the team against the live model (needs a key on the server)

**Outside connections**
- [ ] GSTN filing through a GSP, income tax filing as an ERI, bank feeds, email, SMS, WhatsApp. Each needs an agreement.

## Before real clients use it
- [ ] **A tax expert approves the starting rule versions.** They were compared with official texts and commentary on 2026-12-24 and 20 were
      corrected; see [TAX-RULES-CHECK.md](TAX-RULES-CHECK.md) for the sources and the open questions.
- [ ] Try one real month per return type beside the present software and compare
- [x] MFA, password reset by email, malware scanning, backups with a tested restore, CI, internal security review
- [ ] A server, a domain with HTTPS, an email account, and a backup location away from the server
- [ ] A penetration test by an outside party
