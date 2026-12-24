import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter, useLocation } from "react-router-dom";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { api } from "@/lib/api";
import { ReturnsTab } from "./ReturnsTab";

vi.mock("@/lib/auth", () => ({ useAuth: () => ({ can: () => true }) }));

let progress = {}, filings: Record<string, unknown>[] = [], frequency = "MONTHLY";
const filing = (type: string, status: string, more = {}) => ({ id: type, type, gstRegistrationId: "g1", periodStart: "2026-11-01", periodEnd: "2026-11-30", revisionNo: 0, status, booksChanged: false, allowedActions: [], referenceNo: null, filedOn: null, ...more });
const Where = () => { const l = useLocation(); return <output>{l.pathname + l.search}</output>; };
const open = (url = "/tax?clientId=c1&tab=returns&reg=g1&from=2026-11-01&to=2026-11-30") =>
  render(<QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}><MemoryRouter initialEntries={[url]}><ReturnsTab clientId="c1" /><Where /></MemoryRouter></QueryClientProvider>);
const steps = async () => within(await screen.findByRole("list")).getAllByRole("listitem");

afterEach(cleanup);
beforeEach(() => {
  progress = { clientActive: true, sales: 0, purchases: 0, notPosted: 0, supplierDocuments: 0, toCheck: 0 }; filings = []; frequency = "MONTHLY";
  vi.spyOn(api, "get").mockImplementation(async (path: string) => (path.includes("gst-registrations") ? [{ id: "g1", gstin: "36AAAAA0000A1Z5", stateName: "Telangana", status: "ACTIVE", filingFrequency: frequency }]
    : path.includes("/progress") ? progress : path.startsWith("/returns/") ? filings.find((f) => path.endsWith(String(f.id))) : filings) as never);
});

it("starts with the invoices and prepares the chosen month", async () => {
  const put = vi.spyOn(api, "put").mockResolvedValue({ id: "new" } as never);
  open();
  const s = await steps();
  expect(s).toHaveLength(4);
  expect(within(s[0]).getByText("Next")).toBeTruthy();
  expect(within(s[0]).getByText(/would be nil/)).toBeTruthy();
  fireEvent.click(within(s[1]).getByRole("button", { name: "Prepare" }));
  await waitFor(() => expect(screen.getByRole("status").textContent).toBe("/returns/new"));
  expect(put).toHaveBeenCalledWith("/returns", expect.objectContaining({ type: "GSTR1", gstRegistrationId: "g1", periodStart: "2026-11-01", periodEnd: "2026-11-30" }));
});

it("points to GSTR-2B after GSTR-1 is filed and warns about changed books", async () => {
  progress = { ...progress, sales: 2, purchases: 1 };
  filings = [filing("GSTR1", "FILED", { filedOn: "2026-12-10", referenceNo: "AA1" }), filing("GSTR3B", "DRAFT", { booksChanged: true })];
  open();
  const s = await steps();
  expect(within(s[0]).getByLabelText("Done")).toBeTruthy();
  expect(within(s[1]).getByText(/acknowledgement AA1/)).toBeTruthy();
  expect(within(s[2]).getByText("Next")).toBeTruthy();
  expect(within(s[3]).getByText(/changed after this was calculated/)).toBeTruthy();
  fireEvent.click(within(s[2]).getByRole("button", { name: "Upload GSTR-2B" }));
  expect(screen.getByRole("status").textContent).toBe("/tax?clientId=c1&tab=reconciliation&reg=g1&from=2026-11-01&to=2026-11-30");
});

it("uses the quarter for a quarterly filer and blocks a client that is not active", async () => {
  frequency = "QUARTERLY"; progress = { ...progress, clientActive: false };
  open("/tax?clientId=c1&tab=returns");
  const s = await steps();
  expect(screen.getByLabelText("Quarter")).toBeTruthy();
  expect(screen.getByText(/A partner must approve the client first/)).toBeTruthy();
  expect(within(s[1]).getByRole("button", { name: "Prepare" })).toHaveProperty("disabled", true);
});
