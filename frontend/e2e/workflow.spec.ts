import { expect, test, type APIRequestContext, type Browser, type Locator, type Page } from "@playwright/test";

/** One firm's work from the first sign-in to a filed return, in the order a firm would do it. Runs on an empty installation. */
const TEMP = "TempPassword123";
const PASSWORD = "E2ePassword789";
const ADMIN = { email: process.env.E2E_ADMIN_EMAIL ?? "admin@example.test", temp: process.env.E2E_ADMIN_PASSWORD ?? "" };
const run = Date.now().toString(36);
const PAN = `AAKCE${String(Date.now() % 10000).padStart(4, "0")}F`;
const people = { accountant: `accountant-${run}@example.test`, partner: `partner-${run}@example.test`, expert: `expert-${run}@example.test`, customer: `client-${run}@example.test`, otherFirm: `other-${run}@example.test` };
const tokens: Record<string, string> = {};
let clientId = "";

test.describe.configure({ mode: "serial" });
test.beforeAll(() => { if (!ADMIN.temp) throw new Error("Set E2E_ADMIN_PASSWORD to the first administrator's temporary password"); });

/** Every page is watched: an error in the browser console, a blocked file or a failed server call fails the test. */
async function open(browser: Browser, options = {}): Promise<{ page: Page; problems: string[] }> {
  const page = await (await browser.newContext(options)).newPage();
  const problems: string[] = [];
  page.on("console", (m) => { if (m.type() === "error" && !/status of (401|409)/.test(m.text())) problems.push(m.text()); });
  page.on("pageerror", (e) => problems.push(e.message));
  page.on("response", (r) => { if (r.status() >= 500) problems.push(`${r.status()} ${r.url()}`); });
  return { page, problems };
}

async function signIn(page: Page, email: string, password = PASSWORD) {
  await page.goto("/login");
  await page.getByLabel("Email").fill(email);
  await page.getByLabel("Password").fill(password);
  await page.getByRole("button", { name: "Sign in" }).click();
}

async function api<T = { id: string }>(request: APIRequestContext, token: string, method: string, path: string, data?: unknown, status = [200, 201, 204]): Promise<T> {
  const r = await request.fetch(`/api/v1${path}`, { method, data, headers: { Authorization: `Bearer ${token}` } });
  expect(status, `${method} ${path}: ${r.status()} ${await r.text()}`).toContain(r.status());
  return (r.status() === 204 ? undefined : await r.json()) as T;
}

/** Signs in for the first time and replaces the temporary password. */
async function activate(request: APIRequestContext, email: string) {
  const first = await (await request.post("/api/v1/auth/login", { data: { email, password: TEMP } })).json();
  return (await api<{ accessToken: string }>(request, first.accessToken, "POST", "/auth/change-password", { currentPassword: TEMP, newPassword: PASSWORD })).accessToken;
}

/** Picks the last option of a list whose text contains the given words. */
async function choose(select: Locator, text: string) {
  const option = select.locator("option", { hasText: text }).last();
  await expect(option).toBeAttached();
  await select.selectOption(await option.getAttribute("value"));
}

/** Presses a button and confirms the dialog it opens. */
async function decide(page: Page, button: string) {
  await page.getByRole("button", { name: button }).click();
  await page.getByRole("dialog").getByRole("button", { name: button }).click();
  await expect(page.getByRole("dialog")).toBeHidden();
}

test("the first administrator must replace the temporary password", async ({ browser, request }) => {
  if (process.env.E2E_REUSE) return setUp(request); // second run on the same installation, while writing tests
  const { page, problems } = await open(browser);
  await signIn(page, ADMIN.email, "Wrong-password-1");
  await expect(page.getByRole("alert")).toBeVisible();
  await signIn(page, ADMIN.email, ADMIN.temp);
  await expect(page.getByRole("heading", { name: "Set a new password" })).toBeVisible();
  await page.goto("/clients");
  await expect(page.getByRole("heading", { name: "Set a new password" })).toBeVisible();
  await page.getByLabel("Current password").fill(ADMIN.temp);
  await page.getByLabel("New password", { exact: true }).fill(PASSWORD);
  await page.getByLabel("Confirm new password").fill(PASSWORD);
  await page.getByRole("button", { name: /password/i }).last().click();
  await expect(page.getByRole("link", { name: "CA Firms" })).toBeVisible();
  expect(problems).toEqual([]);
  await setUp(request);
});

/** The firm's staff, and the starting tax rules approved by a tax expert. */
async function setUp(request: APIRequestContext) {
  tokens.admin = (await (await request.post("/api/v1/auth/login", { data: { email: ADMIN.email, password: PASSWORD } })).json()).accessToken;
  for (const [who, role, name] of [["accountant", "ACCOUNTANT", "Asha Nair"], ["partner", "PARTNER", "Ravi Menon"], ["expert", "TAX_EXPERT", "Leela Shah"]] as const) {
    await api(request, tokens.admin, "POST", "/users", { email: people[who], fullName: name, temporaryPassword: TEMP, roles: [role] });
    tokens[who] = await activate(request, people[who]);
  }
  const rules = await api<{ id: string }[]>(request, tokens.expert, "GET", "/tax-rules");
  for (const r of rules) {
    const detail = await api<{ versions: { id: string; status: string }[] }>(request, tokens.expert, "GET", `/tax-rules/${r.id}`);
    for (const v of detail.versions.filter((x) => x.status === "IN_REVIEW")) await api(request, tokens.expert, "POST", `/tax-rules/versions/${v.id}/approve`, { comment: "Test installation" });
  }
}

test("a client is taken on by one person and approved by another", async ({ browser }) => {
  const { page, problems } = await open(browser);
  await signIn(page, people.accountant);
  await page.getByRole("link", { name: "Clients", exact: true }).click();
  await page.getByRole("button", { name: /new client/i }).or(page.getByRole("link", { name: /new client/i })).first().click();
  await page.getByLabel("Display name").fill("Eastern Textiles");
  await page.getByLabel("Legal name").fill("Eastern Textiles Private Limited");
  await page.getByLabel("Entity type").selectOption("PRIVATE_LIMITED");
  await page.getByLabel(/^PAN/).fill(PAN);
  await choose(page.getByLabel("Accountant"), "Asha Nair");
  await choose(page.getByLabel("Reviewer"), "Ravi Menon");
  await page.getByRole("button", { name: "Create client" }).click();
  await expect(page.getByRole("heading", { name: "Eastern Textiles" })).toBeVisible();
  clientId = page.url().match(/clients\/([0-9a-f-]{36})/)![1];
  await expect(page.locator("body")).not.toContainText(PAN);
  await decide(page, "Start verification");
  await decide(page, "Submit for approval");
  await expect(page.getByRole("button", { name: "Approve & activate" })).toHaveCount(0);
  expect(problems).toEqual([]);

  const partner = await open(browser);
  await signIn(partner.page, people.partner);
  await expect(partner.page.getByRole("link", { name: "Clients", exact: true })).toBeVisible();
  await partner.page.goto(`/clients/${clientId}`);
  await decide(partner.page, "Approve & activate");
  await expect(partner.page.getByText("Active", { exact: true }).first()).toBeVisible();
  expect(partner.problems).toEqual([]);
});

test("an entry is prepared, approved, posted and shown in the trial balance", async ({ browser }) => {
  const { page, problems } = await open(browser);
  await signIn(page, people.accountant);
  await expect(page.getByRole("link", { name: "Clients", exact: true })).toBeVisible();
  await page.goto(`/accounting?clientId=${clientId}`);
  await page.getByRole("button", { name: "Use this chart" }).click();
  await page.getByRole("button", { name: "Open year" }).click();
  await expect(page.getByRole("tab", { name: "Journals" })).toBeVisible();
  await page.goto(`/accounting/journals/new?clientId=${clientId}`);
  await page.getByLabel("Narration").fill("Share capital received");
  await choose(page.getByLabel("Line 1 account"), "1121");
  await page.getByLabel("Line 1 debit").fill("500000");
  await choose(page.getByLabel("Line 2 account"), "Share Capital");
  await page.getByLabel("Line 2 credit").fill("500000");
  await page.getByRole("button", { name: "Save draft" }).click();
  await decide(page, "Submit for approval");
  await expect(page.getByRole("button", { name: /^approve/i })).toHaveCount(0);
  const journal = page.url();

  const partner = await open(browser);
  await signIn(partner.page, people.partner);
  await expect(partner.page.getByRole("link", { name: "Clients", exact: true })).toBeVisible();
  await partner.page.goto(journal);
  await decide(partner.page, "Approve");
  await decide(partner.page, "Post to ledger");
  await expect(partner.page.getByText("Posted", { exact: true }).first()).toBeVisible();
  await partner.page.goto(`/accounting?clientId=${clientId}&tab=trial-balance`);
  await expect(partner.page.getByText(/5,00,000\.00/).first()).toBeVisible();
  expect([...problems, ...partner.problems]).toEqual([]);
});

test("a photographed bill is read, and a file with a virus is refused", async ({ browser, request }) => {
  const { page } = await open(browser, { viewport: { width: 1240, height: 900 } });
  await page.setContent(`<body style="font:26px Arial;padding:50px;line-height:1.7"><h2>RAPID TRANSPORT SERVICES</h2><p>GSTIN: 29AABCR1718E1ZL</p><p>TAX INVOICE</p><p>Invoice No: RT/2026/118</p><p>Invoice Date: 14/07/2026</p>
    <p>Taxable Value 10000.00</p><p>CGST 9% 900.00</p><p>SGST 9% 900.00</p><p>Grand Total 11800.00</p></body>`);
  const picture = await page.screenshot({ type: "png" });
  const headers = { Authorization: `Bearer ${tokens.accountant}` };
  const read = await request.post(`/api/v1/invoices/read-bill?clientId=${clientId}`, { headers, multipart: { file: { name: "bill.png", mimeType: "image/png", buffer: picture } } });
  expect(read.status(), await read.text()).toBe(200);
  expect(await read.json()).toMatchObject({ invoiceNumber: "RT/2026/118", invoiceDate: "2026-07-14", total: "11800.00" });

  // The harmless test pattern every scanner knows, joined here so that no scanner reacts to this source file.
  const pattern = ["X5O!P%@AP[4\\PZX54(P^)7CC)7}", "$EICAR-STANDARD-ANTIVIRUS", "-TEST-FILE!$H+H*"].join("");
  const upload = (name: string, text: string) => request.post("/api/v1/documents/upload", { headers, multipart: { clientId, documentType: "OTHER", file: { name, mimeType: "text/csv", buffer: Buffer.from(text) } } });
  const clean = await upload("list.csv", "Date,Amount\n2026-07-14,11800\n");
  expect(clean.status(), await clean.text()).toBe(201);
  const infected = await upload("bad.csv", pattern);
  expect(infected.status()).toBe(422);
  expect(await infected.json()).toMatchObject({ code: "MALWARE_DETECTED" });
});

test("a return is prepared, approved by a partner and recorded as filed", async ({ browser, request }) => {
  const gstin = withCheck(`29${PAN}1Z`);
  const registration = await api(request, tokens.accountant, "POST", `/clients/${clientId}/gst-registrations`, { gstin, registrationType: "REGULAR", effectiveDate: "2020-04-01", filingFrequency: "MONTHLY" });
  const accounts = await api<{ id: string; code: string }[]>(request, tokens.accountant, "GET", `/accounting/chart-of-accounts?clientId=${clientId}`);
  const party = await api(request, tokens.accountant, "POST", "/parties", { clientId, partyType: "CUSTOMER", name: "Lakshmi Stores", stateCode: "29", creditDays: 15 });
  const invoice = await api(request, tokens.accountant, "POST", "/invoices", { clientId, invoiceType: "SALES", partyId: party.id, invoiceDate: "2026-07-10", gstRegistrationId: registration.id,
    lines: [{ description: "Cotton fabric", hsnSac: "5208", accountId: accounts.find((a) => a.code === "4110")!.id, quantity: "10", unitPrice: "1000", gstRate: "18" }] });
  await api(request, tokens.accountant, "POST", `/invoices/${invoice.id}/submit`);
  await api(request, tokens.partner, "POST", `/invoices/${invoice.id}/approve`);
  const filing = await api(request, tokens.accountant, "PUT", "/returns", { clientId, type: "GSTR1", gstRegistrationId: registration.id, periodStart: "2026-07-01", periodEnd: "2026-07-31", inputs: {} });
  await api(request, tokens.accountant, "POST", `/returns/${filing.id}/submit`);

  const { page, problems } = await open(browser);
  await signIn(page, people.partner);
  await expect(page.getByRole("link", { name: "Clients", exact: true })).toBeVisible();
  await page.goto(`/returns/${filing.id}`);
  await expect(page.getByText(/10,000\.00/).first()).toBeVisible();
  await decide(page, "Approve");
  await expect(page.getByText("Approved", { exact: true }).first()).toBeVisible();
  const [file] = await Promise.all([page.waitForEvent("download"), page.getByRole("button", { name: "Portal file" }).click()]);
  const text = await (await file.createReadStream()).toArray();
  expect(JSON.parse(Buffer.concat(text).toString())).toMatchObject({ gstin, fp: "072026" });
  expect(problems).toEqual([]);
});

test("the GST steps show what is done and what comes next", async ({ browser, request }) => {
  const { page, problems } = await open(browser);
  await signIn(page, people.accountant);
  await expect(page.getByRole("link", { name: "Clients", exact: true })).toBeVisible();
  const [registration] = await api(request, tokens.accountant, "GET", `/clients/${clientId}/gst-registrations`);
  const [gstr1] = await api(request, tokens.accountant, "GET", `/returns?clientId=${clientId}`);
  await api(request, tokens.accountant, "POST", `/returns/${gstr1.id}/filed`, { filedOn: "2026-08-10", referenceNo: "AA290726000001A" });
  await page.goto(`/tax?clientId=${clientId}&tab=returns&reg=${registration.id}&from=2026-07-01&to=2026-07-31`);
  const steps = page.getByRole("list", { name: "GST steps for Jul 2026" }).getByRole("listitem");
  await expect(steps).toHaveCount(4);
  await expect(steps.nth(1)).toContainText("AA290726000001A");
  await expect(steps.nth(2)).toContainText("Next");
  await steps.nth(2).getByRole("button", { name: "Upload GSTR-2B" }).click();
  await expect(page.getByLabel("Month")).toHaveValue("2026-07-31");
  await page.getByRole("link", { name: "Back to all steps" }).click();
  await steps.nth(3).getByRole("button", { name: "Prepare" }).click();
  await expect(page.getByRole("heading", { name: "GSTR-3B" })).toBeVisible();
  await expect(page.getByText(/GSTR-2B for this period is not imported/)).toBeVisible();
  await page.getByRole("link", { name: "Returns" }).click();
  await expect(steps.nth(3)).toContainText("Calculated. Check it");
  await narrow(page);
  expect(problems).toEqual([]);
});

test("salaries and a payment abroad are taxed on screen", async ({ browser, request }) => {
  const vendor = await api(request, tokens.accountant, "POST", "/parties", { clientId, partyType: "VENDOR", name: "Northwind Inc", creditDays: 15 });
  const { page, problems } = await open(browser);
  await signIn(page, people.accountant);
  await expect(page.getByRole("link", { name: "Clients", exact: true })).toBeVisible();
  await page.goto(`/tax?clientId=${clientId}&tab=tds`);
  const dialog = page.getByRole("dialog");

  await page.getByRole("button", { name: "Employee", exact: true }).click();
  await dialog.getByLabel("Name as on PAN").fill("Divya Pillai");
  await dialog.getByLabel("PAN", { exact: true }).fill("ABCPD1234E");
  await dialog.getByLabel(/Monthly salary/).fill("1,50,000");
  await expect(dialog.getByLabel(/80C investments/)).toHaveCount(0);
  await dialog.getByLabel(/Tax regime/).selectOption("OLD");
  await dialog.getByLabel(/80C investments/).fill("150000");
  await dialog.getByRole("button", { name: "Save" }).click();
  await expect(dialog).toBeHidden();
  await expect(page.getByText("Divya Pillai")).toBeVisible();
  await expect(page.locator("body")).not.toContainText("ABCPD1234E");

  await page.getByRole("button", { name: "One payment" }).click();
  await dialog.getByLabel("Employee").selectOption({ label: "Divya Pillai" });
  await dialog.getByLabel(/Gross amount/).fill("1,50,000");
  await expect(dialog.getByText(/TDS ₹[\d,.]+ \(/)).toBeVisible();
  await dialog.getByRole("button", { name: "Cancel" }).click();
  await page.getByRole("button", { name: "Record this month" }).click();
  await dialog.getByRole("button", { name: "Record" }).click();
  await expect(page.getByText("Salary", { exact: true })).toBeVisible();

  await page.getByRole("button", { name: "Payee", exact: true }).click();
  await dialog.getByLabel("Vendor").selectOption(vendor.id);
  await choose(dialog.getByLabel("Country of residence"), "UNITED STATES");
  await dialog.getByRole("button", { name: "Save" }).click();
  await expect(dialog).toBeHidden();
  await page.getByRole("button", { name: "Record payment" }).click();
  await dialog.getByLabel("Payee").selectOption(vendor.id);
  await dialog.getByLabel("Nature of income").selectOption("TDS.NR.ROYALTY");
  await dialog.getByLabel("Amount in rupees").fill("1,00,000");
  await expect(dialog.getByText(/Before remitting/)).toBeVisible();
  await dialog.getByRole("button", { name: "Record" }).click();
  await expect(page.getByText("Non-resident", { exact: true })).toBeVisible();

  await page.getByRole("button", { name: "Person responsible" }).click();
  await dialog.getByLabel("Name").fill("Meera Rao");
  await dialog.getByLabel("Designation").fill("Director");
  await dialog.getByLabel("PAN").fill("ABCPR1234E");
  await dialog.getByLabel(/Phone/).fill("9900000001");
  await dialog.getByLabel("Email").fill("meera@example.test");
  await dialog.getByRole("button", { name: "Save" }).click();
  await expect(dialog).toBeHidden();
  expect(problems).toEqual([]);
});

test("the AI team checks a client and a finding becomes a task", async ({ browser }) => {
  const { page, problems } = await open(browser);
  await signIn(page, people.partner);
  await page.getByRole("link", { name: "AI Team" }).click();
  await page.getByRole("button", { name: "Check every client" }).click();
  await expect(page.getByText("Checking now…")).toHaveCount(0, { timeout: 30_000 });
  await page.goto(`/team?clientId=${clientId}`);
  await expect(page.getByRole("heading", { name: "Coordinator's conclusion" })).toBeVisible();
  await expect(page.getByText("From fixed checks")).toBeVisible(); // no AI key here
  await expect(page.getByRole("region", { name: / specialist$/ })).toHaveCount(4);
  await page.getByRole("button", { name: "Make a task" }).first().click();
  await page.getByRole("dialog").getByLabel("Due").fill("2027-01-15");
  await page.getByRole("dialog").getByRole("button", { name: "Make the task" }).click();
  await expect(page.getByText(/^Task made by/)).toBeVisible();
  expect(problems).toEqual([]);
});

test("a client sees only their own page", async ({ browser, request }) => {
  await api(request, tokens.accountant, "POST", `/client-access/${clientId}/logins`, { email: people.customer, fullName: "Kiran Rao", temporaryPassword: TEMP });
  await api(request, tokens.accountant, "POST", `/client-access/${clientId}/requests`, { title: "July bank statement", documentType: "BANK_STATEMENT" });
  tokens.customer = await activate(request, people.customer);
  const { page, problems } = await open(browser, { viewport: { width: 390, height: 844 } });
  await signIn(page, people.customer);
  await expect(page.getByText("July bank statement")).toBeVisible();
  await expect(page.getByRole("link", { name: "Clients", exact: true })).toHaveCount(0);
  await narrow(page);
  expect(problems).toEqual([]);
  for (const path of ["/clients", `/clients/${clientId}`, "/users", "/tax-rules", "/team/overview", `/accounting/trial-balance?clientId=${clientId}&asOf=2026-07-31`]) await api(request, tokens.customer, "GET", path, undefined, [403]);
});

test("a new firm starts empty and cannot reach the first firm's client", async ({ request }) => {
  await api(request, tokens.admin, "POST", "/platform/firms", { name: "Other & Co", contactEmail: "office@example.test", maxUsers: 5, maxClients: 5, adminName: "Farah Khan", adminEmail: people.otherFirm, adminTemporaryPassword: TEMP });
  const token = await activate(request, people.otherFirm);
  expect((await api<{ items: unknown[] }>(request, token, "GET", "/clients")).items).toEqual([]);
  await api(request, token, "GET", `/clients/${clientId}`, undefined, [403, 404]);
});

for (const [size, viewport] of [["computer", { width: 1366, height: 800 }], ["phone", { width: 390, height: 844 }]] as const) {
  test(`every page opens cleanly on a ${size}`, async ({ browser }) => {
    test.setTimeout(150_000);
    const { page, problems } = await open(browser, { viewport });
    await signIn(page, people.partner);
    await expect(page.getByRole("heading").first()).toBeVisible();
    const tabs = ["journals", "invoices", "parties", "items", "recurring", "bank", "cash-book", "trial-balance", "profit-loss", "balance-sheet", "cash-flow", "ageing", "registers", "ledger", "chart", "budgets", "periods"];
    for (const path of ["/", "/clients", `/clients/${clientId}`, "/documents", "/compliance", "/tax-rules", "/team", `/team?clientId=${clientId}`, "/assistant", "/audit", "/settings", "/account", ...tabs.map((t) => `/accounting?clientId=${clientId}&tab=${t}`),
      ...["returns", "reconciliation", "tds", "challans", "income", "assets", "notices"].map((t) => `/tax?clientId=${clientId}&tab=${t}`)]) {
      await page.goto(path);
      await expect(page.getByRole("heading").first(), path).toBeVisible();
      await page.waitForLoadState("networkidle");
      await expect(page.getByRole("button", { name: /try again|retry/i }), path).toHaveCount(0);
      await narrow(page, path);
      expect(problems, path).toEqual([]);
    }
  });
}

/** Nothing may push the page wider than the screen; wide tables scroll inside their own box. */
async function narrow(page: Page, path = page.url()) {
  expect(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth), `${path} is wider than the screen`).toBeLessThanOrEqual(1);
}

function withCheck(first14: string) {
  const digits = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
  let sum = 0;
  for (let i = 0; i < 14; i++) { const p = digits.indexOf(first14[i]) * (i % 2 ? 2 : 1); sum += Math.floor(p / 36) + (p % 36); }
  return first14 + digits[(36 - (sum % 36)) % 36];
}
