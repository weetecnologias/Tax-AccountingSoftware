# TAXPILOT AI — Backlog

Legend: **P1** Phase 1 carry-over · **P2** Phase 2 (accounting engine) · later phases summarised.

## Phase 1 — delivered 2026-11-21 (see PROGRESS.md)

## Phase 1 carry-over
- [ ] CI pipeline (GitHub Actions: `mvn verify`, `npm test`, `npm run build`) and branch protection on `main`
- [ ] Route-level code splitting (frontend bundle is ~1 MB)
- [ ] Log each reveal of full PAN / bank number (access log), not only downloads
- [ ] Persist `Document` and other non-BaseEntity rows via `persist()` (currently `merge()`, functionally correct)
- [ ] Add Mockito as a Java agent in the test JVM (JDK self-attach warning)
- [ ] MFA (TOTP) enrolment and enforcement for ADMIN/PARTNER
- [ ] Forgot-password flow (needs SMTP provider)
- [ ] Redis-backed distributed rate limiting (current limiter is in-process)
- [ ] Document versions (re-upload as new version of an existing document)
- [ ] Client KYC checklist per entity type
- [ ] Playwright end-to-end suite
- [ ] Encryption-key rotation tooling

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
- [ ] Cash book and bank book views; monthly / quarterly / half-yearly presets
- [ ] Receipt / payment allocation to specific invoices (ageing currently allocates newest-first)
- [ ] "Reviewed by" sign-off and version on exported reports
- [ ] Bank import column-mapping screen for layouts the header detection cannot recognise
- [ ] Redis + background job runner with retries and dead-letter (large statement imports)
- [ ] Per-entity chart templates (individual, firm, company) and template versioning UI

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
- [ ] Exports and SEZ supplies (zero-rated) as their own category
- [ ] Rules 42 and 43 reversals calculated instead of entered

**Income tax, TDS and TCS**
- [x] Computation with regime comparison; AIS/26AS/Form 16 lines; tax audit working; 1961 and 2025 Acts **[FC]**
- [x] TDS/TCS deduction, deposit and quarterly statement; fixed assets with both depreciation methods **[FC]**
- [ ] MAT and AMT; capital loss set-off; business loss against special-rate gains
- [ ] ITR JSON for the department's utility; TDS file in the department's FVU format
- [ ] Salary TDS and payments to non-residents
- [ ] CMA data **[FC]** (low priority)

**Books**
- [x] Items, stock at weighted average, closing entry, bulk GST rate change; budgets **[FC]**
- [x] Tally XML import; text PDF bank statements **[FC]**
- [ ] Scanned PDF statements and invoice scanning (OCR)

**Assistant**
- [x] Questions and notice drafts with identifiers removed; off by default; cannot change anything
- [ ] First run against the live model (needs a key on the server)

**Outside connections**
- [ ] GSTN filing through a GSP, income tax filing as an ERI, bank feeds, email, SMS, WhatsApp. Each needs an agreement.

## Before real clients use it
- [ ] **A tax expert checks all 71 starting rule versions against the official text and approves them.** They were prepared from
      published material and were not all confirmed on an official source.
- [ ] Try one real month per return type beside the present software and compare
- [ ] MFA, password reset by email, malware scanning on, backups with a tested restore, CI, security review
