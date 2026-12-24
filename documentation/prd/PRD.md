# TAXPILOT AI — Product Requirements (summary)

The authoritative source is the master specification V3. This file records scope decisions and the
phase plan the team is executing against.

## Product

An AI-assisted accounting, GST, income-tax and compliance department for one internal accounting
organisation serving many clients (companies, firms, LLPs, proprietorships, individuals, HUFs, trusts).
A **client** is a taxpayer serviced by the organisation; a **user** is a staff member who logs in.

## Non-negotiables

1. Deterministic engines compute every financial and tax figure; AI may extract, classify and explain.
2. Maker-checker: the preparer of a consequential item cannot approve it.
3. No statutory filing or payment without human authorisation and a confirmed external acknowledgement.
4. Mock integrations are always labelled as mock.
5. Every consequential change is auditable; posted financial records are immutable.

## Phases

| Phase | Deliverable | Status |
|---|---|---|
| 0 | Architecture, ERD, PRD/SRS, UI/UX spec, API contracts, backlog | Done (this folder) |
| 1 | Login, users/roles, dashboard, clients + onboarding, document upload/storage, audit log | Done (in `develop`) |
| 2A | CoA + template, periods, journals with maker-checker, reversal, GL, trial balance, P&L, balance sheet | Done (branch `feature`) |
| 2B.1 | Letterhead + approval policy, customers/vendors, GST invoices, bank statement import and reconciliation | Done (in `develop`) |
| 2B.2 | Cash flow, comparisons, recurring journals, year-end close, credit/debit notes, ageing, registers, PDF/Excel, tax invoice PDF, GST rate review | Done (branch `feature`) |
| 3 | Rules engine; GST: registers, GSTR-1, GSTR-2B reconciliation, IMS, ITC, GSTR-3B, GSTR-9, e-invoice / e-way bill files; Tally import; PDF bank statements | Done (branch `feature`) |
| 4 | (ITR-2, 3, 5, 6 and 7 open) Income-tax engine: taxpayer profiles, AIS/TIS/26AS, Form 16, computation, regimes, ITR drafts, Income-tax Act 2025, Form 3CD, CMA data | Done (branch `feature`) |
| 5 | TDS/TCS (old and new Act), AP, AR, fixed assets, inventory, compliance calendar, client document collection | Done (branch `feature`) |
| 6 | AI workforce: a coordinator and four specialists inside the Java server (accounting, GST, income tax & TDS, audit). The nine agents and the Python service first planned were not needed: the other work is done by fixed programs | Built (branch `feature`); not yet run with the live model |
| 7 | GSP / ERI / bank integrations (sandbox first) | Planned |
| 8 | Production readiness | Planned |

Scope added on 2026-12-24 beyond the master specification: IMS, Tally import, Income-tax Act 2025, Form 3CD, CMA data and
client document collection. See [FEATURE-COMPARISON.md](FEATURE-COMPARISON.md).

## External and legal dependencies (owner: business)

| Dependency | Needed for | Notes |
|---|---|---|
| GSP / ASP agreement with GSTN | Phase 7 GST filing APIs | Software alone grants no filing authority |
| Income Tax ERI registration (Type 1/2) | Phase 7 ITR filing | Requires application, sandbox, production approval |
| Approved LLM / OCR provider with Indian data-protection review | Phase 6 | DPDP processing location, retention, contract |
| SMTP / email provider | Notifications, password reset | Phase 2 |
| Official, reviewed tax-rule sources (rates, due dates) | Phases 3–5 | Must be loaded via the rule-review workflow |
| Hosting with encrypted storage and backups | Phase 8 | |
