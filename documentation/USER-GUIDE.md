# TAXPILOT AI — Who does what, and where

## Three levels of login

| Level | Who | What they see | Where it is created |
|---|---|---|---|
| Platform | The operator of TaxPilot | All CA firms (names, limits, usage, not their clients' data), the rulebook | First administrator from `.env` |
| CA firm | Partners, accountants, viewers of one firm | Only that firm's clients, books and returns | **CA Firms → New firm** creates the firm and its first administrator, who adds staff in **Settings → Users** |
| Client | The firm's client | Only its own requests, documents, shared returns and due dates | **Clients → (client) → Client portal → Add login** |

Separation between firms is enforced in the database (row-level security), not only on the screens.
Every new login gets a temporary password that must be changed at first sign-in.

## Where to change things

| To change | Go to | Who may |
|---|---|---|
| GST, TDS and TCS rates, thresholds, income tax slabs, surcharge, depreciation, late fees, due dates | **Tax Rules** → open the rule → **Change this rule** | Drafted by one tax expert, approved by another |
| An extended due date for one period | **Tax Rules** → the due-date rule → new version with that period in "overrides" | Same |
| GST rate of a client's items | **Accounting → Items & stock → Change a GST rate** (all items of an HSN at once) | Accountant |
| Which filings apply to a client | **Compliance & Tasks → Client's calendar** | Partner, accountant |
| Letterhead and whether a person may approve their own work | **Settings → Organisation** | Firm administrator |
| Staff, roles and permissions | **Settings → Users / Roles** | Firm administrator |
| Firm limits, suspension, message to every firm | **CA Firms** | Platform administrator |
| Assistant and AI discussion on or off, state of outside connections | **Settings → Connections** | Firm administrator |

## What happens when the law changes

1. A tax expert opens the rule and drafts a new version: start date, section or notification number, source, new values and at
   least one worked example with the correct answer.
2. The examples are calculated on the spot. A version with a failing example cannot be submitted.
3. The screen lists the work the change affects.
4. A different person approves it.
5. Every firm's staff are notified in the app, and by push on devices where they turned it on.
6. Calculations pick the version by the date of the transaction. Earlier periods keep the earlier rule, filed returns do not
   change, and open drafts are marked "Books changed" until recalculated.

TaxPilot does not read notifications from government sites by itself. Someone must enter the change.

## The AI team

**AI Team** in the menu. Choose a client, choose the date up to which records are checked, and press **Start the team**.
**Check every client** does the same for all active clients, without AI and at no cost.

1. Four specialists check the client's records: accounting, GST, income tax & TDS, and audit & compliance. These checks are fixed
   programs. Every figure comes from the books, and "What was checked" lists what could not be checked and why.
2. Each finding goes to the specialists it affects. For example, a bill entered twice is passed to GST, because credit may be claimed twice.
3. If an administrator switched the AI on and the server has a key, each specialist writes an opinion, they answer each other, and the
   coordinator writes a conclusion with the points on which they disagree. You can ask the team a question.
4. You decide. **Make a task** puts the finding on the task list. **Dismiss** needs a reason; for an urgent finding it also needs a
   partner or administrator. A dismissed finding returns when its figures change.

The team cannot post, change, approve or file anything. A check that depends on a tax rule nobody has approved is skipped and shown as not checked.
Text that the AI wrote is marked. Amounts in it that were not in the records are listed under "Check before relying on this".

## GST, month by month

**GST & Income Tax → Returns** lists the steps for the chosen GSTIN and month (or quarter), what is done, and what comes next.

1. **Enter and post the invoices.** Returns are calculated from posted invoices only. Drafts are left out, and the step says how many there are.
2. **GSTR-1.** Prepare, check, send for approval. After approval, download the portal file, take it through the GST offline tool to the
   portal, file there, and record the filing with its acknowledgement number.
3. **GSTR-2B.** Download the JSON file from the GST portal and upload it. TaxPilot compares it with the purchases. Credit is given only on
   purchases that suppliers reported.
4. **GSTR-3B.** Prepare, check, approve. There is no upload file: enter the figures on the portal, pay and file there, then record the filing
   and the challan.

If invoices or GSTR-2B change after a return was calculated, the step says so and the return must be calculated again.
Returns can be prepared only for active clients. TaxPilot does not file on the portal.

## Workflows

| Work | Steps |
|---|---|
| GST month | See "GST, month by month" above |
| E-invoice, e-way bill | Posted invoice → download the file → upload on the portal → record the numbers |
| TDS on salaries | Add employees and their declarations → **Record this month** → challan → "TDS statement: salaries" → approve → download the text file → check it in the File Validation Utility → record filing |
| Payments to non-residents | Vendor under Books → its country, status, residency certificate and Form 41 in **TDS & TCS** → payment with the treaty rate → challan → "TDS statement: non-residents" |
| TDS/TCS | Record the deduction (rate and threshold applied) → challan → quarterly statement → approve → record filing |
| Income tax | Books and other details → AIS/26AS lines → both regimes compared → approve → file in the department's utility → record filing |
| Fixed assets | Register → depreciation schedule under both laws → approve → draft journal |
| Notice | Record → dated task → draft reply → approve → send on the portal → record → close |
| Scanned bill or statement | Upload the picture or PDF → TaxPilot reads it → a person checks every figure before saving |
| Bill settlement | Receipt or payment → choose the bills it pays, or oldest first |
| Loan application | Income tax, CMA data → actual and projected years → export |
| Client documents | Ask → client is notified → uploads → accept or ask again |
| Moving from Tally | Export XML → check → import → send journals for approval together |
