# API: rules, returns, portal and platform

The live definition is at `/api/v1/openapi`. All paths start with `/api/v1`; amounts are decimal strings.

| Path | Purpose |
|---|---|
| `/platform/firms`, `/platform/broadcast` | Create, limit, suspend, reactivate firms; reset a firm administrator; message all firms |
| `/tax-rules`, `/tax-rules/{id}/versions`, `/tax-rules/versions/{id}/submit·approve·reject·impact` | Rulebook with maker-checker |
| `/notifications`, `/notifications/push-subscriptions` | Notices and web push |
| `/work/items`, `/work/summary`, `/work/tasks`, `/work/generate`, `/work/tax-profiles/{clientId}` | Compliance calendar and tasks |
| `/returns`, `/returns/{id}/submit·approve·reopen·filed·export` | GSTR-1, GSTR-3B, GSTR-9, TDS/TCS statements, depreciation, income tax, tax audit |
| `/gst/{registrationId}/gstr2b·reconciliation·rematch·unpaid-suppliers·progress`, `/gst/inward/{id}/match·ims`, `/gst/itc/{invoiceId}` | GSTR-2B and credit |
| `/invoices/{id}/portal`, `/invoices/{id}/portal/file` | E-invoice and e-way bill |
| `/withholding`, `/withholding/preview`, `/challans` | TDS/TCS and tax payments |
| `/withholding/employees`, `/withholding/salaries`, `/withholding/salaries/run·preview` | Salary TDS |
| `/withholding/non-residents`, `/withholding/non-residents/payments·preview`, `/withholding/countries`, `/withholding/deductor` | Payments abroad; person responsible for TDS |
| `/returns/{id}/itr-draft` | Draft ITR-1 and ITR-4 file |
| `/gst/{registration}/luts`, `/invoices/{id}/shipping-bill` | Letters of undertaking, export shipping bills |
| `/invoices/read-bill`, `/documents/{id}/versions`, `/clients/{clientId}/kyc` | Reading scanned bills, document versions, identity papers |
| `/accounting/settlements`, `/accounting/cash-book`, `/accounting/report-versions`, `/accounting/chart-templates` | Bill settlement, cash and bank book, reviewed reports, chart templates |
| `/jobs`, `/platform/keys` | Background work; change of the encryption key |
| `/auth/mfa/begin·confirm·disable`, `/auth/forgot-password`, `/auth/reset-password` | Two-step sign-in and password reset |
| `/assets`, `/tax-statements`, `/notices` | Fixed assets, AIS/26AS lines, notices |
| `/items`, `/items/stock·closing-entry·rate-change`, `/budgets`, `/imports/tally` | Stock, budgets, Tally |
| `/client-access/{clientId}`, `/portal` | Firm side and client side of the portal |
| `/assistant`, `/integrations` | Assistant and outside connections |
| `/team/status`, `/team/overview`, `/team/runs`, `/team/runs/all`, `/team/runs/{id}` | AI team: state, open findings per client, start and read a review (`clientId`, `asOf`, `useAi`, `question`) |
| `/team/findings/{id}/task·dismiss` | A person's decision on a finding |

Client logins hold only `PORTAL_ACCESS`; every other endpoint refuses them (tested over all GET endpoints).
