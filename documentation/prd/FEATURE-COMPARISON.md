# Feature comparison: TAXPILOT AI and eight Indian products

Checked on 24 December 2026. This replaces the version made earlier the same day.

## Main findings

1. **Our biggest gap is the last step: filing.** TallyPrime, Zoho Books, BUSY, ClearTax, CompuTax and Gen GST all state some form of
   direct GST upload or filing. Our product prepares files and a person uploads them.
2. **We are behind the CA tax products on income tax and TDS.** CompuTax and Genius state ITR-1 to ITR-7, and ClearTax ITR-1 to ITR-6.
   We draft ITR-1 and ITR-4 only, and those drafts cannot be uploaded. We have no TDS correction statements and no Form 16
   (now Form 130). Our TDS files have not been tried in the government's File Validation Utility (FVU).
3. **A team of AI agents with a coordinator is not a new idea in India.** InLedge states eight agents and an orchestrator that hands out
   the work and waits for approval. Do not advertise ours as the first. See section 6.
4. **AI is now normal in the large products.** Tally has Docs by Ira, Zoho has Zia and (since 23 November 2026) Claude agents in
   workflow rules, and BUSY has AI Voucher Scan. Our assistant and our AI team are
   built but have never run against the live model.
5. **Our real strengths are control and breadth.** These are approval enforced in the books, dated tax rules with a second person's
   approval, firms separated in the database, and books and tax work in one product. No page read for the eight products stated both
   full bookkeeping and ITR preparation.
6. **We are not ready for real clients.** The starting tax rules were checked and 20 corrected ([details](../TAX-RULES-CHECK.md)), but still need a tax expert's approval, and there is no live server yet.

## How to read the tables

| Mark | Meaning for other products | Meaning for TAXPILOT AI |
|---|---|---|
| Yes | The vendor states it has this | Built |
| Part | Limited, indirect, a separate edition, or the vendor's own pages disagree | Partly built, or a file is only prepared for manual upload, or never tried in the official utility |
| No | The vendor's own page says it does not do this | Not built |
| ? | Not stated on the pages read. **It may still exist** | – |

A star (*) means the entry rests on a search extract or a listing site, not on a vendor page we opened. Everything about other products is
what the vendor states. Nobody tested them.

**What each column covers.** Zoho = Zoho Books, plus Zoho Practice and Zoho Payroll where noted. BUSY = BUSY 21 and BUSY Magic.
ClearTax = its products for tax experts; its products for large businesses are marked "Part". Winman = CA-ERP, Winman GST and Winman TDS.
CompuTax = the CompuOffice family. Genius = SAG Infotech's Genius, Gen GST, Gen TDS and Gen Payroll. TaxOne = Vyapar TaxOne, formerly Suvit.
Several of these are sold separately.

## 1. Accounting

| Feature | TAXPILOT AI | TallyPrime | Zoho | BUSY | ClearTax | Winman | CompuTax | Genius | TaxOne |
|---|---|---|---|---|---|---|---|---|---|
| Full bookkeeping | Yes | Yes | Yes | Yes | ? | ? | ? | ? | Part (a) |
| Approval step | Yes | ? | Yes (b) | Yes (c) | ? | ? | ? | ? | ? |
| Audit trail / edit log | Yes | Yes | Yes | Yes | ? | ? | ? | Part | ? |
| Bank statement import | Yes | Yes | Yes | Yes | ? | ? | Part | ? | Yes |
| PDF bank statements | Yes (d) | Part (e) | Yes (f) | No (g) | ? | ? | ? | ? | Yes |
| Live bank feeds | No | Yes | Yes | ? | ? | ? | ? | ? | ? |
| GST rates tied to dates | Yes | Yes* | Part | Yes | ? | ? | ? | ? | ? |
| Schedule III statements | No (h) | Yes (i) | Yes | Part (j) | ? | Part (k) | Yes | ? | ? |
| Depreciation | Yes | No* (l) | Yes (b) | Yes | ? | Yes | Yes | Yes | ? |
| Inventory | Yes | Yes | Yes | Yes | ? | ? | ? | ? | ? |
| Payroll | No (m) | Yes | Yes (b) | Yes (c) | ? | ? | Yes | Yes | ? |
| Import from Tally | Yes | – | Yes | Yes | Yes | Yes | Yes | Yes | Part (a) |

- (a) TaxOne prepares entries and sends them to Tally. It does not claim to keep the books itself.
- (b) By plan: approvals from Professional, fixed assets and payroll from Premium.
- (c) BUSY 21 Enterprise. The BUSY Smart page lists approvals as "Coming soon", and payroll is not listed for BUSY Magic.
- (d) Text and scanned PDFs. Scans need the text-reading program on the server, and a person checks every figure.
- (e) Tally's Docs by Ira guide states PDF bank statements. One answer in its FAQ says they are not supported, another says they are.
- (f) Read through a third party, Perfios.
- (g) The BUSY 21 page says "Excel/CSV Format Only".
- (h) The earlier version said "Part". The code has ordinary balance sheet and profit and loss reports, not the Schedule III format.
- (i) An add-on for Release 7.1 or later, for companies that do not follow Ind AS.
- (j) Stated as available on one BUSY page and "Coming soon" on another.
- (k) Training videos mention Companies Act 2013 grouping for final accounts. Schedule III is not named.
- (l) A Tally page says depreciation is not calculated automatically and is entered by journal.
- (m) TDS on salaries is built. Payslips, PF and ESI are not.

## 2. GST

| Feature | TAXPILOT AI | TallyPrime | Zoho | BUSY | ClearTax | Winman | CompuTax | Genius | TaxOne |
|---|---|---|---|---|---|---|---|---|---|
| GSTR-1 | Part (a) | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Part (b) |
| GSTR-3B | Part (a) | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Part (b) |
| GSTR-9 annual return | Part (a) | Part (c) | Yes | Yes (d) | Yes | Yes | Yes | Yes | ? |
| Direct GST upload or filing | No | Yes (e) | Yes (e) | Yes (e) | Part (e) | ? | Yes (e) | Yes (e) | Part (b) |
| GSTR-2A/2B reconciliation | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes | Yes |
| IMS (accept/reject supplier invoices) | Part (f) | Yes | Yes | Yes | Part* (g) | ? | Yes* | Yes | Yes |
| E-invoice made live | No (h) | Yes | Yes | Yes | Part (g) | Part (i) | Part (i) | Yes | ? |
| E-way bill made live | No (h) | Yes | Yes | Yes | Part (g) | ? | Part | Yes | ? |
| GST notices | Part (j) | ? | ? | Yes (d) | Part (g) | ? | ? | ? | Yes |

- (a) Figures and files are prepared here and filed on the portal by hand. The GSTR-1 file has not been tried in the government's offline tool.
- (b) One TaxOne post describes Excel or JSON files "ready to send" for final submission on the portal; another page speaks of GSTN integration.
- (c) Release 7.2 (12 October 2026) exports GSTR-9 figures to a file.
- (d) BUSY 21. For BUSY Magic, GSTR-9 is upcoming and notices are "Coming soon".
- (e) How each vendor describes it:
  - **TallyPrime:** files GSTR-1 with an OTP login and EVC or DSC. GSTR-3B is uploaded, then finished on the portal.
  - **Zoho Books:** pushes and files GSTR-1 with an OTP.
  - **BUSY:** "Direct, JSON & Template".
  - **ClearTax:** uploads with an OTP; its GSTR-1 steps finish on the government portal.
  - **CompuTax:** "automatic filing" on the GST site.
  - **Gen GST:** direct filing where GSTN provides it, with EVC or DSC.
- (f) Decisions are recorded here but not sent to the portal.
- (g) Offered in ClearTax's products for large businesses.
- (h) We make the upload file and record the number that the portal gives.
- (i) Winman has a video on e-invoice JSON upload. CompuTax lists an e-invoice add-on without describing it.
- (j) Recording, dated task, draft reply, approval and closing are built. Notices are not fetched from the portal.

## 3. Income tax, TDS and audit

| Feature | TAXPILOT AI | TallyPrime | Zoho | BUSY | ClearTax | Winman | CompuTax | Genius | TaxOne |
|---|---|---|---|---|---|---|---|---|---|
| ITR preparation | Part (a) | ? | ? | ? | Yes | Yes | Yes | Yes | ? |
| ITR forms stated | 1 and 4, draft | ? | ? | ? | 1 to 6 | Not listed | 1 to 7 | 1 to 7 | ? |
| ITR e-filing from the software | No | ? | ? | ? | Yes | Yes | Yes | Yes | ? |
| AIS / 26AS / Form 16 import | Part (b) | ? | ? | ? | Part (c) | Yes | Yes | Yes | ? |
| TDS returns | Part (d) | Yes | Part (e) | Part (f) | Yes | Yes | Yes | Yes | ? |
| TDS correction statements | No | ? | ? | ? | Yes | Yes | Yes | Yes | ? |
| FVU check | No (d) | Yes | Part (e) | Part (f) | Yes | Yes | Yes | Yes | ? |
| Form 16 / 130 generation | No | Yes | Yes (e) | ? (f) | Yes | Yes | Yes | Yes | ? |
| Tax audit report (3CD) | Part (g) | ? | ? | ? | Yes | Yes | Yes | Yes | ? |
| CMA data for bank loans | Yes | ? | ? | ? | ? | ? | Yes | Yes | ? |

- (a) Computation, regime comparison and minimum tax are built. The ITR-1 and ITR-4 drafts match the published layout but need a software ID
  from the department before upload.
- (b) Lines are typed or imported as CSV. Nothing is fetched from the tax portal.
- (c) ClearTax states Form 16 and 26AS. AIS is not mentioned.
- (d) Text files for Forms 138, 140 and 144 are built but were never tried in the FVU. Missing: TCS file, salary details for the last quarter,
  government deductors and Form 141.
- (e) Zoho's page says Zoho Books "currently doesn't support TDS return filing". Zoho Payroll makes the salary TDS text file, which the user
  checks in the FVU, and Form 16.
- (f) BUSY makes a Form 26Q text file; the user checks it in the FVU and uploads it. BUSY Magic lists TDS filing as upcoming. Form 16A is
  stated, Form 16 is not.
- (g) A working paper for the Form 3CD clauses that the books can answer. It is not the finished report.

TallyPrime 7.2 and Gen TDS both state the new forms (138, 140, 143 and 144) and FVU 1.2.

## 4. Running a CA practice

| Feature | TAXPILOT AI | TallyPrime | Zoho | BUSY | ClearTax | Winman | CompuTax | Genius | TaxOne |
|---|---|---|---|---|---|---|---|---|---|
| Many clients in one place | Yes | Part | Yes (a) | Part | Yes | Part | Yes | Yes | Yes |
| Tasks and filing status | Yes | ? | Yes (a) | ? | Part | ? | Yes | Part | Yes |
| Several users | Yes | Yes | Yes | Yes | Yes | Part* | Yes | Yes | Part |
| Role permissions | Yes | Yes* | Yes | Yes | Yes* | ? | Yes | Yes (b) | ? |
| Separate space for each CA firm | Yes (c) | Own copy | ? | Own copy | ? | Own copy | ? | ? | ? |
| Separate login for each client | Yes | ? | Yes (a) | ? | ? | ? | Yes | ? | ? |
| Client document collection | Yes | ? | Yes (a) | ? | ? | ? | Part | ? | Yes |
| WhatsApp | No | Yes | Yes | Yes | ? | ? | ? | Yes (b) | Yes |
| Mobile app | No (d) | Part (e) | Yes | Yes | Yes (f) | ? | Part (g) | Yes (b) | ? |
| Where data is kept | Operator's server (h) | Own computer; cloud access offered | Cloud | Own computer; cloud is extra | Cloud | Windows program | Own and cloud | Windows; Gen GST also online | ? |

- (a) Zoho Practice.
- (b) Stated for Gen GST.
- (c) Several firms share one installation and are kept apart by the database. "Own copy" means each firm installs its own program.
- (d) Works in a browser, with browser notifications.
- (e) Reports in a browser, and the TallyIra app for sending documents.
- (f) ClearPro on Google Play.
- (g) Stated for the document product only.
- (h) The deployment files are ready, but no live server is running yet.

## 5. AI features and prices

| Feature | TAXPILOT AI | TallyPrime | Zoho | BUSY | ClearTax | Winman | CompuTax | Genius | TaxOne |
|---|---|---|---|---|---|---|---|---|---|
| Invoice scanning | Yes (a) | Yes | Yes | Yes | ? | ? | ? | ? | Yes |
| AI chat or assistant | Part (b) | ? | Yes | Part | Part (c) | ? | ? | ? | Yes |
| AI in matching or coding entries | No (d) | Yes | Part (e) | Part (f) | Yes | ? | Yes | ? | Yes |
| Named AI agents | Part (g) | ? | Yes | Part | Part (c) | ? | ? | ? | ? |
| AI team with a coordinator | Part (g) | ? | ? | ? | ? | ? | ? | ? | ? |

**What each vendor states**

- **TAXPILOT AI:** (a) text reading from pictures on our own server; a person checks it. (b) Questions and notice drafts with identifiers removed,
  off by default, unable to post or file; it has **never run against the live model**. (d) Our bank matching uses fixed rules, not AI.
  (g) Four specialists and a coordinator. Their checks of the books, the hand-offs and the task list work today without AI. Their written
  opinions and discussion are built and tested with a stand-in, but have **never run against the live model**.
- **TallyPrime:** Docs by Ira reads invoices and bank statements and prepares entries for review before posting. English only, no handwriting.
- **Zoho Books:** Ask Zia (chat), CoCreate Agent (builds sales documents from a request), report forecasts and anomalies, and Zia Invoice Agent.
  Since 23 November 2026, Claude agents can run as a workflow step: the agent suggests, and the user accepts or declines (Premium and above,
  with the customer's own key). (e) Suggested bank categories are in early access.
- **BUSY:** AI Voucher Scan and "BUSY Magic Agent". The pages read do not explain what the agent does. (f) AI bank reconciliation is "Coming soon".
- **ClearTax:** AI-powered reconciliation for tax experts. (c) For large businesses, named agents; see section 6.
- **CompuTax:** match and mismatch in CompuGst "through artificial intelligence". A product called CompuTds_AI is listed without any AI described.
- **Genius:** none stated for Genius or Gen GST. SAG sells SAGMate AI separately, for company filings and financial statement review.
- **TaxOne:** AI ledger mapping, invoice reading and reconciliation, a chatbot that sends documents to clients, and "CAGPT" for questions.
- **Winman:** none stated on the pages read.

**Published prices** (before GST; vendor's own page unless starred)

| Product | Price |
|---|---|
| TAXPILOT AI | Not set |
| TallyPrime* | Silver ₹22,500 or from ₹750 a month; Gold ₹67,500 or from ₹2,250 a month |
| Zoho Books | Free to ₹9,599 a month per organisation. Zoho Practice: US$0 to US$179 a month; no current rupee price confirmed |
| BUSY | Magic ₹5,000 to ₹50,000 for 360 days; BUSY 21 licence ₹11,000 to ₹22,000 (single user) |
| ClearTax | Not published for tax experts |
| Winman | Not published by the vendor. Listing sites disagree* |
| CompuTax | Not published by the vendor. Resellers disagree* |
| Genius | ₹15,000, then ₹7,000 to update. Gen TDS ₹6,000, then ₹3,500. Gen GST online ₹10,000 or ₹15,000 |
| TaxOne | Shown only after sign-up. A competitor's article reports ₹7,000 a year* |

## 6. Who already claims several AI agents

| Vendor | What it states | Coordinator? | Limits of the claim |
|---|---|---|---|
| **InLedge** | Eight agents: purchase, sales, bank, GST reconciliation, TDS, input credit, inventory, manufacturing | **Yes.** An orchestrator "hands the work to the right agents and waits for your approval" | Demo by booking; no price. ITR is not mentioned |
| **Clear (ClearTax)** | Ten agents: five "available now" (insights, notices, audit and advisory, governance, litigation), five "coming soon" | Not described | For large businesses. People review the output |
| **Filtax (Fullestop)** | Press release: "multi-agent orchestration" for CA practices, with human review* | Claimed in the press release | The release could not be opened. Its own site describes only an "AI engine" for GST |
| **GSTHero (Covoro)** | Blog: invoice, reconciliation, return filing, alert and audit trail agents that "communicate laterally" | No | Undated blog post |
| **Aarka** | ReconOS, TaxOS, AuditOS and Aarka Books, for CA firms | Not described | Work is handed back for review "every time". No price |
| **Fortax** | A "multi-agent assistant" with a CA Expert agent and a document analyst | Not described | Another Fortax page describes one assistant |
| **LEDGERS** | Agents for sales, GST compliance and payroll | Not described | No approval step described |
| **Turia** | Practice agents: document collection, delivery, invoicing, payments | Not described | Office work, not tax calculation. From ₹6,999 a year |
| **EvolucentAI** | A CEO agent that brings agents together and routes work to them | In effect, yes | The page opened had no GST or income tax content; a search extract described CA agents* |
| **Hisabkitab** | Audit, tax, receivables and payables agents | Not described | Planned, as reported by another company's blog |

IndiaFilings announced an "agentic AI platform" on 27 May 2026 but named no agents. An individual CA's entry on ICAI's AI site also lists an
"Agentic Orchestrator" for audit work.

**What this means for our AI team.** A coordinator with specialists and human approval already exists as a claim, and InLedge is the closest.
Agents that discuss a case with each other were not clearly described by the vendors read, but GSTHero's blog comes near. Better selling points
are what surrounds the AI: approved rules with sources, removed identifiers, and no power to post or file. The opinions and
the discussion should be claimed only after a run with the live model.

## 7. Where we stand

**Ahead, going by the pages read**

| Strength | Our evidence | What the comparison shows |
|---|---|---|
| Books and tax work in one product | Accounting, GST, income tax, TDS and CMA modules are built | None of the eight stated both full bookkeeping and ITR preparation. Our tax side is weaker than the CA tax products |
| Approval for every posting | Enforced on the server; posted entries cannot be changed, and the database checks debit = credit. A firm may allow people to approve their own work | Zoho and BUSY offer approvals on higher editions |
| Tax rules with source, dates, worked examples and a second person's approval | Rules engine with tests; the rule version is stored with each calculation | Not stated by the eight. We did not search each one for it, so it may exist |
| Many CA firms and their clients on one installation, kept apart | Database row-level security, with tests for firm separation | Zoho Practice and CompuTax also give clients a login. Firm separation was not described |

**Level:** bookkeeping, inventory, bank statement import including PDFs, GSTR-2B matching, CMA data, tasks, roles, client documents, invoice scanning.

**Behind, most important first**

1. Direct GST filing, live e-invoice and live e-way bill. These need an agreement with a GST Suvidha Provider.
2. Income tax returns: ITR-2, 3, 5, 6 and 7, and e-filing. This needs registration as an e-Return Intermediary.
3. TDS: FVU check, correction statements, Form 16/130, TCS file and last-quarter salary details.
4. Live bank feeds, WhatsApp and a mobile app.
5. Proof in use: no live server, no expert-approved starting rules, no outside security test, and an assistant never run live.

Smaller gaps are Schedule III format, payroll, and a complete Form 3CD.

## 8. Suggested order of work

1. Try the TDS files in the FVU and the GSTR-1 file in the government's offline tool. This needs no agreement and turns "Part" into proof.
2. Get the starting tax rules approved by a tax expert.
3. Add TDS correction statements, Form 130 and Schedule III format.
4. Start the GST Suvidha Provider and e-Return Intermediary applications early, because they depend on other parties.
5. Add ITR-3, ITR-5 and ITR-6 before ITR-2 and ITR-7, if most clients are businesses.
6. Run the assistant and the AI team live with test data before relying on their opinions.

## 9. Limits of this comparison

- It covers public pages only. No demo, trial or sign-up was used, and no vendor was contacted.
- Pages were read through an automated reader that summarises them. Check any claim against the page before quoting it in sales material.
- Our own column comes from the backlog, the user guide and the code. The full test suite was run on the same day.
- **Pages that could not be opened:** several of Tally's marketing and price pages, Zoho Practice's India page, ClearTax's IMS page, and Filtax's
  press release. Tally's prices therefore rest on search extracts.
- **Pages that disagree:** BUSY (GSTR-9, Schedule III, approvals), Docs by Ira (bank statements), TaxOne (GST filing), Fortax.
- **Still unknown:** Winman (CMA, IMS, roles, price), TaxOne (ITR, TDS, mobile, roles), CompuTax (price, e-invoice), Genius (Schedule III,
  client login), and TDS corrections in TallyPrime and BUSY.
- The AI search was broad but not complete. Other vendors may make similar claims.
- **Before relying on this for sales or pricing**, ask for demos of Winman, CompuTax, Genius and InLedge.

## Sources

All opened or searched on 24 December 2026. Star = search extract only.

- **TallyPrime:** [features by release](https://help.tallysolutions.com/tallyprime-features-release-wise/),
  [Release 7.2, 12 Oct 2026](https://help.tallysolutions.com/release-notes-tallyprime-7-2/),
  [GSTR-1 filing](https://help.tallysolutions.com/india-gst-filing-gstr1-tally/),
  [GSTR-3B](https://help.tallysolutions.com/file-gstr-3b/)*,
  [TDS returns and FVU](https://help.tallysolutions.com/tally-prime/india-tds/tds-filing-returns-tally/)*,
  [payroll and Form 16](https://help.tallysolutions.com/payroll-faq/)*,
  [Schedule III FAQ](https://help.tallysolutions.com/schedule-iii-for-division-i-faq/),
  [Docs by Ira, updated 9 Dec 2026](https://help.tallysolutions.com/docs-by-ira/),
  [Docs by Ira FAQ](https://help.tallysolutions.com/docs-by-ira-faq/),
  [user roles](https://help.tallysolutions.com/security-levels/)*,
  [depreciation](https://tallysolutions.com/business-guides/fixed-asset-register-depreciation-accounting-tallyprime/)*,
  [GST rate changes](https://tallysolutions.com/gst/gst-rate-change-how-to-update-gst-rates-in-tallyprime/)*,
  [prices](https://tallysolutions.com/buy-tally/)*
- **Zoho:** [prices](https://www.zoho.com/in/books/pricing/), [what's new](https://zoho.com/in/books/whats-new.html),
  [AI features](https://www.zoho.com/in/books/help/ai-features/ai-features.md),
  [GSTR-1 filing](https://www.zoho.com/in/books/help/gst/gstr1-filing.html),
  [TDS returns not supported](https://www.zoho.com/in/books/kb/taxes/file-tds-returns.html),
  [statement formats](https://www.zoho.com/in/books/help/banking/add-transactions.html),
  [moving from Tally](https://www.zoho.com/in/books/help/migration/tally-to-zoho-books.html)*,
  [Zoho Practice](https://www.zoho.com/practice), [Practice features](https://www.zoho.com/practice/features/),
  [Payroll Form 24Q](https://www.zoho.com/in/payroll/help/employer/taxes-and-forms/form-24q.html),
  [Payroll prices and Form 16/130](https://www.zoho.com/in/payroll/pricing/)*
- **BUSY:** [features](https://busy.in/explore-more-features), [BUSY Smart](https://busy.in/smart/), [prices](https://busy.in/pricing.md),
  [accounting](https://busy.in/accounting-software.md), [GST](https://busy.in/gst-accounting-software), [Enterprise](https://busy.in/enterprise/),
  [BUSY 21](https://busy.in/busy-21-software/), [TDS](https://busy.in/tds/),
  [TDS return steps](https://busy.in/faqs/how-do-i-generate-download-and-file-tds-returns-in-busy-answerid-55965/)
- **ClearTax:** [tax experts](https://cleartax.in/tax-experts), [TDS](https://cleartax.in/tds), [TaxCloud](https://cleartax.in/taxcloud),
  [ClearGST](https://docs.cleartax.in/product-help-and-support/for-tax-experts/clearpro-suite/cleargst.md),
  [GSTR-1 steps](https://docs.cleartax.in/product-help-and-support/for-tax-experts/clearpro-suite/cleargst/file-returns/gstr-1.md),
  [user roles](https://docs.cleartax.in/product-help-and-support/for-tax-experts/clearpro-suite/cleargst/get-started-with-cleargst/account-setup/add-new-members-to-business)*,
  [IMS and notices for large businesses](https://docs.cleartax.in/product-help-and-support/clear-finance-cloud/release-notes-clear-finance-cloud)*,
  [AI agents](https://www.cleartax.com/global/ai-agents-for-tax-compliance)
- **Winman:** [home](https://www.winmansoftware.com/), [training videos](https://www.winmansoftware.com/support/training-videos/),
  [listing: SoftwareSuggest](https://www.softwaresuggest.com/winman-ca-erp)
- **CompuTax:** [products](https://www.computaxonline.com/product.htm), [income tax](https://computaxonline.com/product/income-tax-software),
  [GST](https://computaxonline.com/product/gst-filing-software),
  [CA firm guide, 29 Apr 2026](https://www.computaxonline.com/blog/post/2026/04/29/practice-management-software-ca-firms-itr-gst-tds-fy-2026-27),
  [CompuTax's own IMS article](https://www.computaxonline.com/blog/post/2026/07/09/gst-itc-auto-restriction-gstr-2b-gstr-3b-hard-locking)*.
  The IMS entry comes from an extract of the release notes on its demo site.
- **SAG Infotech:** [home and prices](https://saginfotech.com/), [Genius](https://saginfotech.com/genius.aspx),
  [Gen GST](https://saginfotech.com/gst-software.aspx), [Gen TDS](https://saginfotech.com/GeneTds.aspx),
  [module guide](https://blog.saginfotech.com/genius-tax-filing-software-ca-cs-professionals), [SAGMate AI](https://saginfotech.com/sagmateai.aspx)*
- **Vyapar TaxOne:** [home](https://taxone.vyapar.com/), [GST](https://taxone.vyapar.com/gst-reconciliation-feature),
  [chat](https://taxone.vyapar.com/taxone-chat), [pricing page](https://taxone.vyapar.com/pricing), [ICAI listing](https://bs.icai.org/suvit-2/),
  [GSTR-3B post](https://taxone.vyapar.com/post/top-monthly-gst-filing-tools)*,
  [price reported by a competitor](https://www.aiaccountant.com/blog/vyapar-taxone-pricing)
- **AI agents:** [InLedge](https://inledge.com/), [Filtax](https://filtax.com/),
  [Filtax press release](https://lifestyle.middletownlifemagazine.com/story/683526/fullestops-ai-lab-launches-filtax-com-autonomous-agentic-ai-platform-for-indian-ca-practices-gst-compliance/)*,
  [GSTHero](https://gsthero.com/blog/the-new-era-of-gst-automation-begins-with-covoro-and-agentic-ai/), [Aarka](https://aarka-website.pages.dev/),
  [Fortax](https://fortax.in/nfc/), [Fortax, second page](https://ai.a8a.in/), [LEDGERS](https://ledgers.cloud/in/agent/ledgers-ai-agents),
  [Turia](https://turia.in/), [EvolucentAI](https://evolucentai.com/en/ca),
  [Hisabkitab report, 11 Nov 2026](https://beancount.io/blog/2026/11/11/hisabkitab-sixfold-revenue-ca-partner-program-ai-accounting-guide),
  [IndiaFilings, 27 May 2026](https://theprint.in/ani-press-releases/indiafilings-launches-agentic-ai-platform-to-simplify-incorporation-and-tax-filing/2942813/),
  [ICAI use case](https://ai.icai.org/usecases_details.php?id=174)
- **Carried over from the earlier version, not opened again:** [BUSY reconciliation](https://busy.in/accounting-software/gstr-reconciliation/),
  [Zoho Books GST](https://www.zoho.com/in/books/gst-accounting-software/), [TaxOne data entry](https://taxone.vyapar.com/data-entry-automation-feature)
